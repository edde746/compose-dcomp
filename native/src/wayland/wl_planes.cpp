#include "wl_host_internal.h"

#include <fcntl.h>
#include <sys/mman.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>

static void shm_buffer_release(void* data, wl_buffer* buffer) {
    (void)buffer;
    auto* buf = static_cast<WlShmBuffer*>(data);
    if (buf) {
        buf->busy = false;
    }
}

static const wl_buffer_listener kShmBufListener = {
    .release = shm_buffer_release,
};

static int create_anon_shm_fd(size_t size) {
    int fd = -1;
#ifdef __linux__
    fd = memfd_create("compose-dcomp-shm", MFD_CLOEXEC);
#endif
    if (fd < 0) {
        char tmpl[] = "/tmp/compose-dcomp-shm-XXXXXX";
        fd = mkstemp(tmpl);
        if (fd >= 0) {
            unlink(tmpl);
            fcntl(fd, F_SETFD, FD_CLOEXEC);
        }
    }
    if (fd < 0) return -1;
    if (ftruncate(fd, static_cast<off_t>(size)) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

bool wl_shm_create_buffer(wl_shm* shm, uint32_t width, uint32_t height, WlShmBuffer& out) {
    wl_shm_destroy_buffer(out);
    if (!shm || width == 0 || height == 0) return false;
    const uint64_t stride64 = static_cast<uint64_t>(width) * 4ull;
    const uint64_t size64 = stride64 * static_cast<uint64_t>(height);
    if (size64 == 0 || size64 > (256ull * 1024ull * 1024ull)) return false;

    const size_t size = static_cast<size_t>(size64);
    int fd = create_anon_shm_fd(size);
    if (fd < 0) return false;

    void* data = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (data == MAP_FAILED) {
        close(fd);
        return false;
    }

    wl_shm_pool* pool = wl_shm_create_pool(shm, fd, static_cast<int32_t>(size));
    if (!pool) {
        munmap(data, size);
        close(fd);
        return false;
    }

    wl_buffer* buffer = wl_shm_pool_create_buffer(
        pool,
        0,
        static_cast<int32_t>(width),
        static_cast<int32_t>(height),
        static_cast<int32_t>(stride64),
        WL_SHM_FORMAT_ARGB8888
    );
    if (!buffer) {
        wl_shm_pool_destroy(pool);
        munmap(data, size);
        close(fd);
        return false;
    }

    out.buffer = buffer;
    out.pool = pool;
    out.data = data;
    out.size_bytes = size;
    out.fd = fd;
    out.width = width;
    out.height = height;
    out.busy = false;
    wl_buffer_add_listener(out.buffer, &kShmBufListener, &out);
    return true;
}

void wl_shm_destroy_buffer(WlShmBuffer& buf) {
    if (buf.buffer) {
        wl_buffer_destroy(buf.buffer);
        buf.buffer = nullptr;
    }
    if (buf.pool) {
        wl_shm_pool_destroy(buf.pool);
        buf.pool = nullptr;
    }
    if (buf.data && buf.data != MAP_FAILED) {
        munmap(buf.data, buf.size_bytes);
        buf.data = nullptr;
    }
    if (buf.fd >= 0) {
        close(buf.fd);
        buf.fd = -1;
    }
    buf.size_bytes = 0;
    buf.width = 0;
    buf.height = 0;
    buf.busy = false;
}

static void apply_plane_geometry(DcompPlane* plane) {
    if (!plane || !plane->owner || !plane->surface || !plane->subsurface) return;
    DcompWindow* win = plane->owner;
    const float scale = (win->dpi_scale > 0.0f) ? win->dpi_scale : 1.0f;

    if (!plane->visible || !plane->has_bounds) {
        if (plane->synth) {
            std::lock_guard<std::mutex> lock(plane->synth->mutex);
            if (plane->synth->attached_plane == plane) {
                plane->synth->attached_visible = false;
            }
        }
        wl_surface_attach(plane->surface, nullptr, 0, 0);
        wl_surface_commit(plane->surface);
        return;
    }

    const float x = plane->bounds_x;
    const float y = plane->bounds_y;
    const float w = plane->bounds_w;
    const float h = plane->bounds_h;

    // Always intersect with the supplied clip rect (matching Windows dcomp_planes.cpp):
    // Compose's boundsInWindow() returns Rect.Zero (0,0,0,0) when scrolled/clipped completely out of view.
    float vis_l = std::max(x, plane->clip_l);
    float vis_t = std::max(y, plane->clip_t);
    float vis_r = std::min(x + w, plane->clip_r);
    float vis_b = std::min(y + h, plane->clip_b);

    const float vis_w = vis_r - vis_l;
    const float vis_h = vis_b - vis_t;
    if (vis_w < 1.0f || vis_h < 1.0f || w < 1.0f || h < 1.0f) {
        if (plane->synth) {
            std::lock_guard<std::mutex> lock(plane->synth->mutex);
            if (plane->synth->attached_plane == plane) {
                plane->synth->attached_visible = false;
            }
        }
        wl_surface_attach(plane->surface, nullptr, 0, 0);
        wl_surface_commit(plane->surface);
        return;
    }

    if (plane->synth) {
        std::lock_guard<std::mutex> lock(plane->synth->mutex);
        if (plane->synth->attached_plane == plane) {
            plane->synth->attached_surface = plane->surface;
            plane->synth->attached_visible = plane->visible;
        }
    }

    const int32_t pos_x = static_cast<int32_t>(std::lround(vis_l / scale));
    const int32_t pos_y = static_cast<int32_t>(std::lround(vis_t / scale));
    wl_subsurface_set_position(plane->subsurface, pos_x, pos_y);

    if (plane->viewport) {
        const int32_t dst_w = std::max<int32_t>(1, static_cast<int32_t>(std::lround(vis_w / scale)));
        const int32_t dst_h = std::max<int32_t>(1, static_cast<int32_t>(std::lround(vis_h / scale)));
        wp_viewport_set_destination(plane->viewport, dst_w, dst_h);

        const bool is_clipped =
            (std::fabs(vis_l - x) > 0.5f) || (std::fabs(vis_t - y) > 0.5f) ||
            (std::fabs(vis_w - w) > 0.5f) || (std::fabs(vis_h - h) > 0.5f);

        uint32_t synth_w = 0;
        uint32_t synth_h = 0;
        if (is_clipped && plane->synth) {
            std::lock_guard<std::mutex> lock(plane->synth->mutex);
            synth_w = plane->synth->width;
            synth_h = plane->synth->height;
        }

        if (is_clipped && synth_w > 0 && synth_h > 0) {
            const double sx = std::clamp((static_cast<double>(vis_l - x) / static_cast<double>(w)) * synth_w, 0.0, static_cast<double>(synth_w - 1));
            const double sy = std::clamp((static_cast<double>(vis_t - y) / static_cast<double>(h)) * synth_h, 0.0, static_cast<double>(synth_h - 1));
            const double sw = std::clamp((static_cast<double>(vis_w) / static_cast<double>(w)) * synth_w, 1.0, static_cast<double>(synth_w));
            const double sh = std::clamp((static_cast<double>(vis_h) / static_cast<double>(h)) * synth_h, 1.0, static_cast<double>(synth_h));

            // Clamp in wl_fixed_t units so rounding can never exceed buffer dimensions (out_of_buffer error)
            const wl_fixed_t max_w_fx = wl_fixed_from_int(static_cast<int>(synth_w));
            const wl_fixed_t max_h_fx = wl_fixed_from_int(static_cast<int>(synth_h));
            const wl_fixed_t fx_x = std::clamp(wl_fixed_from_double(sx), 0, std::max(0, max_w_fx - wl_fixed_from_int(1)));
            const wl_fixed_t fx_y = std::clamp(wl_fixed_from_double(sy), 0, std::max(0, max_h_fx - wl_fixed_from_int(1)));
            const wl_fixed_t fx_w = std::clamp(wl_fixed_from_double(sw), wl_fixed_from_int(1), max_w_fx - fx_x);
            const wl_fixed_t fx_h = std::clamp(wl_fixed_from_double(sh), wl_fixed_from_int(1), max_h_fx - fx_y);
            wp_viewport_set_source(plane->viewport, fx_x, fx_y, fx_w, fx_h);
        } else {
            // Unset source crop so wp_viewport always maps the full attached buffer regardless of buffer resolution
            wp_viewport_set_source(
                plane->viewport,
                wl_fixed_from_int(-1),
                wl_fixed_from_int(-1),
                wl_fixed_from_int(-1),
                wl_fixed_from_int(-1)
            );
        }
    }

    // Re-attach synthetic buffer if visible and buffer exists
    if (plane->synth) {
        std::lock_guard<std::mutex> lock(plane->synth->mutex);
        WlShmBuffer& front = plane->synth->buffers[plane->synth->front_idx];
        if (front.buffer) {
            wl_surface_attach(plane->surface, front.buffer, 0, 0);
            wl_surface_damage_buffer(plane->surface, 0, 0, static_cast<int32_t>(front.width), static_cast<int32_t>(front.height));
        }
    }

    wl_surface_commit(plane->surface);
    win->planes_need_commit = true;
}

void wl_planes_rebuild_order(DcompWindow* win) {
    if (!win || !win->surface) return;

    auto cmp = [](const DcompPlane* a, const DcompPlane* b) {
        if (a->z_order != b->z_order) return a->z_order < b->z_order;
        return a->seq < b->seq;
    };
    std::stable_sort(win->underlay_planes.begin(), win->underlay_planes.end(), cmp);
    std::stable_sort(win->overlay_planes.begin(), win->overlay_planes.end(), cmp);

    // Place underlays strictly below parent Compose surface in ascending z_order
    wl_surface* anchor = win->surface;
    for (auto it = win->underlay_planes.rbegin(); it != win->underlay_planes.rend(); ++it) {
        DcompPlane* p = *it;
        if (p && p->subsurface && p->surface) {
            wl_subsurface_place_below(p->subsurface, anchor);
            anchor = p->surface;
        }
    }

    // Place overlays strictly above parent Compose surface in ascending z_order
    anchor = win->surface;
    for (DcompPlane* p : win->overlay_planes) {
        if (p && p->subsurface && p->surface) {
            wl_subsurface_place_above(p->subsurface, anchor);
            anchor = p->surface;
        }
    }
    win->planes_need_commit = true;
}

void wl_planes_reposition_all(DcompWindow* win) {
    if (!win) return;
    for (DcompPlane* p : win->underlay_planes) apply_plane_geometry(p);
    for (DcompPlane* p : win->overlay_planes) apply_plane_geometry(p);
}

void wl_planes_pre_commit(DcompWindow* win) {
    if (!win) return;
    for (DcompPlane* p : win->underlay_planes) {
        if (p && p->surface && p->is_synced) {
            wl_surface_commit(p->surface);
        }
    }
    for (DcompPlane* p : win->overlay_planes) {
        if (p && p->surface && p->is_synced) {
            wl_surface_commit(p->surface);
        }
    }
}

void wl_planes_detach_all(DcompWindow* win) {
    if (!win) return;
    auto detach_vec = [](std::vector<DcompPlane*>& vec) {
        for (DcompPlane* p : vec) {
            if (!p) continue;
            if (p->synth) {
                std::lock_guard<std::mutex> lock(p->synth->mutex);
                if (p->synth->attached_plane == p) {
                    p->synth->attached_plane = nullptr;
                    p->synth->attached_surface = nullptr;
                    p->synth->attached_visible = false;
                }
            }
            p->synth = nullptr;
            if (p->external_child_subsurface) {
                wl_subsurface_destroy(p->external_child_subsurface);
                p->external_child_subsurface = nullptr;
            }
            p->external_child_surface = nullptr;
            if (p->viewport) {
                wp_viewport_destroy(p->viewport);
                p->viewport = nullptr;
            }
            if (p->subsurface) {
                wl_subsurface_destroy(p->subsurface);
                p->subsurface = nullptr;
            }
            if (p->surface) {
                wl_surface_destroy(p->surface);
                p->surface = nullptr;
            }
        }
    };
    detach_vec(win->underlay_planes);
    detach_vec(win->overlay_planes);
}

void wl_planes_orphan_all(DcompWindow* win) {
    if (!win) return;
    wl_planes_detach_all(win);
    for (DcompPlane* p : win->underlay_planes) {
        if (p) p->owner = nullptr;
    }
    for (DcompPlane* p : win->overlay_planes) {
        if (p) p->owner = nullptr;
    }
    win->underlay_planes.clear();
    win->overlay_planes.clear();
}

void wl_planes_composite_for_capture(
    DcompWindow* win,
    uint8_t* dst_bgra,
    uint32_t dst_w,
    uint32_t dst_h,
    bool overlay_pass
) {
    if (!win || !dst_bgra) return;
    const auto& vec = overlay_pass ? win->overlay_planes : win->underlay_planes;
    for (DcompPlane* p : vec) {
        if (!p || !p->visible || !p->has_bounds || !p->synth) continue;

        std::lock_guard<std::mutex> lock(p->synth->mutex);
        const uint32_t sw = p->synth->width;
        const uint32_t sh = p->synth->height;
        if (sw == 0 || sh == 0 || p->synth->last_bgra.size() < static_cast<size_t>(sw) * sh * 4u) {
            continue;
        }

        const float bx = p->bounds_x;
        const float by = p->bounds_y;
        const float bw = p->bounds_w;
        const float bh = p->bounds_h;
        if (bw < 1.0f || bh < 1.0f) continue;

        float cl = std::max(bx, p->clip_l);
        float ct = std::max(by, p->clip_t);
        float cr = std::min(bx + bw, p->clip_r);
        float cb = std::min(by + bh, p->clip_b);

        const int32_t x0 = std::max<int32_t>(0, static_cast<int32_t>(std::floor(cl)));
        const int32_t y0 = std::max<int32_t>(0, static_cast<int32_t>(std::floor(ct)));
        const int32_t x1 = std::min<int32_t>(static_cast<int32_t>(dst_w), static_cast<int32_t>(std::ceil(cr)));
        const int32_t y1 = std::min<int32_t>(static_cast<int32_t>(dst_h), static_cast<int32_t>(std::ceil(cb)));
        if (x1 <= x0 || y1 <= y0) continue;

        const uint8_t* src = p->synth->last_bgra.data();
        for (int32_t y = y0; y < y1; ++y) {
            const float v = (static_cast<float>(y) + 0.5f - by) / bh;
            const uint32_t sy = static_cast<uint32_t>(std::clamp(v * static_cast<float>(sh), 0.0f, static_cast<float>(sh - 1)));
            for (int32_t x = x0; x < x1; ++x) {
                const float u = (static_cast<float>(x) + 0.5f - bx) / bw;
                const uint32_t sx = static_cast<uint32_t>(std::clamp(u * static_cast<float>(sw), 0.0f, static_cast<float>(sw - 1)));
                const size_t si = (static_cast<size_t>(sy) * sw + sx) * 4u;
                const size_t di = (static_cast<size_t>(y) * dst_w + static_cast<size_t>(x)) * 4u;
                dst_bgra[di + 0] = src[si + 0];
                dst_bgra[di + 1] = src[si + 1];
                dst_bgra[di + 2] = src[si + 2];
                dst_bgra[di + 3] = 255u;
            }
        }
    }
}

// ---- Public Plane C ABI ----

DCOMP_API DcompResult dcomp_plane_create(
    DcompWindow* win,
    int32_t layer,
    int32_t z_order,
    DcompPlane** out_plane
) {
    if (!win || !out_plane || !win->compositor || !win->subcompositor || !win->surface) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_plane = nullptr;

    auto* plane = new (std::nothrow) DcompPlane();
    if (!plane) return DCOMP_ERR_OUT_OF_MEMORY;

    plane->owner = win;
    plane->layer = (layer == DCOMP_PLANE_OVERLAY) ? DCOMP_PLANE_OVERLAY : DCOMP_PLANE_UNDERLAY;
    plane->z_order = z_order;
    plane->seq = g_wl_state.plane_seq_gen.fetch_add(1, std::memory_order_relaxed);
    plane->visible = true;

    plane->surface = wl_compositor_create_surface(win->compositor);
    if (!plane->surface) {
        delete plane;
        return DCOMP_ERR_DCOMP;
    }

    // Empty input region so Compose handles pointer/touch hit-testing cleanly
    wl_region* empty_input = wl_compositor_create_region(win->compositor);
    if (empty_input) {
        wl_surface_set_input_region(plane->surface, empty_input);
        wl_region_destroy(empty_input);
    }

    plane->subsurface = wl_subcompositor_get_subsurface(win->subcompositor, plane->surface, win->surface);
    if (!plane->subsurface) {
        wl_surface_destroy(plane->surface);
        delete plane;
        return DCOMP_ERR_DCOMP;
    }

    // Default to desynchronized so external/synthetic video surfaces can animate at 60fps with 0 Compose redraws
    wl_subsurface_set_desync(plane->subsurface);
    plane->is_synced = false;

    if (win->viewporter) {
        plane->viewport = wp_viewporter_get_viewport(win->viewporter, plane->surface);
    }

    auto& vec = (layer == DCOMP_PLANE_OVERLAY) ? win->overlay_planes : win->underlay_planes;
    vec.push_back(plane);
    wl_planes_rebuild_order(win);

    g_wl_state.live_planes.fetch_add(1, std::memory_order_relaxed);
    *out_plane = plane;
    return DCOMP_OK;
}

DCOMP_API void dcomp_plane_destroy(DcompPlane* plane) {
    if (!plane) return;
    if (plane->synth) {
        std::lock_guard<std::mutex> lock(plane->synth->mutex);
        if (plane->synth->attached_plane == plane) {
            plane->synth->attached_plane = nullptr;
            plane->synth->attached_surface = nullptr;
            plane->synth->attached_visible = false;
        }
    }
    plane->synth = nullptr;

    if (plane->owner) {
        DcompWindow* win = plane->owner;
        auto& vec = (plane->layer == DCOMP_PLANE_OVERLAY) ? win->overlay_planes : win->underlay_planes;
        vec.erase(std::remove(vec.begin(), vec.end(), plane), vec.end());
        win->planes_need_commit = true;
    }

    if (plane->external_child_subsurface) {
        wl_subsurface_destroy(plane->external_child_subsurface);
        plane->external_child_subsurface = nullptr;
    }
    if (plane->viewport) {
        wp_viewport_destroy(plane->viewport);
        plane->viewport = nullptr;
    }
    if (plane->subsurface) {
        wl_subsurface_destroy(plane->subsurface);
        plane->subsurface = nullptr;
    }
    if (plane->surface) {
        wl_surface_destroy(plane->surface);
        plane->surface = nullptr;
    }

    g_wl_state.live_planes.fetch_sub(1, std::memory_order_relaxed);
    delete plane;
}

DCOMP_API DcompResult dcomp_plane_set_content_swapchain(DcompPlane* plane, uint64_t swapchain_ptr) {
    if (!plane) return DCOMP_ERR_INVALID_ARG;

    if (plane->synth) {
        std::lock_guard<std::mutex> lock(plane->synth->mutex);
        if (plane->synth->attached_plane == plane) {
            plane->synth->attached_plane = nullptr;
            plane->synth->attached_surface = nullptr;
            plane->synth->attached_visible = false;
        }
    }
    plane->synth = nullptr;

    if (swapchain_ptr != 0) {
        // Validate against live registered DcompSyntheticUnderlay instances (never cast arbitrary foreign pointers)
        auto* candidate = u64_to_ptr<DcompSyntheticUnderlay>(swapchain_ptr);
        {
            std::lock_guard<std::mutex> glock(g_wl_state.mutex);
            if (g_wl_state.active_synths.find(candidate) == g_wl_state.active_synths.end() ||
                candidate->magic != kWlSynthMagic) {
                return DCOMP_ERR_INVALID_ARG;
            }
        }
        DcompPlane* prev_plane = nullptr;
        {
            std::lock_guard<std::mutex> lock(candidate->mutex);
            if (candidate->attached_plane && candidate->attached_plane != plane) {
                prev_plane = candidate->attached_plane;
            }
            candidate->attached_plane = plane;
            candidate->attached_surface = plane->surface;
            candidate->attached_visible = plane->visible && plane->has_bounds;
        }
        if (prev_plane && prev_plane->synth == candidate) {
            prev_plane->synth = nullptr;
            if (prev_plane->surface) {
                wl_surface_attach(prev_plane->surface, nullptr, 0, 0);
                wl_surface_commit(prev_plane->surface);
            }
        }
        plane->synth = candidate;
        apply_plane_geometry(plane);
    } else if (plane->surface) {
        wl_surface_attach(plane->surface, nullptr, 0, 0);
        wl_surface_commit(plane->surface);
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_plane_set_content_visual(DcompPlane* plane, uint64_t visual_ptr) {
    if (!plane || !plane->owner) return DCOMP_ERR_INVALID_ARG;

    if (plane->external_child_subsurface) {
        wl_subsurface_destroy(plane->external_child_subsurface);
        plane->external_child_subsurface = nullptr;
    }
    plane->external_child_surface = nullptr;

    if (visual_ptr != 0 && plane->owner->subcompositor && plane->surface) {
        auto* child = u64_to_ptr<wl_surface>(visual_ptr);
        if (child != plane->surface) {
            plane->external_child_surface = child;
            plane->external_child_subsurface =
                wl_subcompositor_get_subsurface(plane->owner->subcompositor, child, plane->surface);
        }
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_plane_set_bounds(
    DcompPlane* plane,
    float x_px,
    float y_px,
    float width_px,
    float height_px,
    float clip_left_px,
    float clip_top_px,
    float clip_right_px,
    float clip_bottom_px
) {
    if (!plane) return DCOMP_ERR_INVALID_ARG;
    if (!std::isfinite(x_px) || !std::isfinite(y_px) ||
        !std::isfinite(width_px) || !std::isfinite(height_px) ||
        !std::isfinite(clip_left_px) || !std::isfinite(clip_top_px) ||
        !std::isfinite(clip_right_px) || !std::isfinite(clip_bottom_px)) {
        return DCOMP_ERR_INVALID_ARG;
    }

    plane->bounds_x = x_px;
    plane->bounds_y = y_px;
    plane->bounds_w = width_px;
    plane->bounds_h = height_px;
    plane->clip_l = clip_left_px;
    plane->clip_t = clip_top_px;
    plane->clip_r = clip_right_px;
    plane->clip_b = clip_bottom_px;
    plane->has_bounds = true;

    apply_plane_geometry(plane);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_plane_set_visible(DcompPlane* plane, int32_t visible) {
    if (!plane) return DCOMP_ERR_INVALID_ARG;
    plane->visible = (visible != 0);
    apply_plane_geometry(plane);
    return DCOMP_OK;
}

DCOMP_API uint64_t dcomp_plane_get_native_visual(DcompPlane* plane) {
    if (!plane || !plane->surface) return 0;
    return ptr_to_u64(plane->surface);
}

// ---- Synthetic Underlay Surface (Wayland wl_shm double-buffered) ----

static void draw_synthetic_bgra(uint8_t* dst, uint32_t w, uint32_t h, float phase) {
    const float bar_pos = std::fmod(std::max(0.0f, phase) * 0.35f, 1.0f);
    const int32_t bar_cx = static_cast<int32_t>(bar_pos * static_cast<float>(w));
    const int32_t bar_half = std::max<int32_t>(10, static_cast<int32_t>(w / 24u));
    const uint32_t border = 4u;

    const float wave = 0.5f + 0.5f * std::sin(phase * 2.2f);
    const uint8_t base_r = static_cast<uint8_t>(26.0f + 42.0f * wave);
    const uint8_t base_g = static_cast<uint8_t>(48.0f + 56.0f * (1.0f - wave));
    const uint8_t base_b = static_cast<uint8_t>(105.0f + 75.0f * wave);

    for (uint32_t y = 0; y < h; ++y) {
        uint8_t* row = dst + static_cast<size_t>(y) * w * 4u;
        const bool is_y_border = (y < border || y + border >= h);
        const uint8_t grad_g = static_cast<uint8_t>(std::min<uint32_t>(255u, base_g + (y * 64u) / std::max<uint32_t>(1u, h)));
        for (uint32_t x = 0; x < w; ++x) {
            uint8_t* px = row + static_cast<size_t>(x) * 4u;
            if (is_y_border || x < border || x + border >= w) {
                // Bright green border RGB(0, 255, 64) matching Windows synthetic underlay
                px[0] = 64u;  // B
                px[1] = 255u; // G
                px[2] = 0u;   // R
                px[3] = 255u; // A
            } else {
                const int32_t diag = static_cast<int32_t>(x) - bar_cx - static_cast<int32_t>(y / 4u);
                if (std::abs(diag) <= bar_half) {
                    // Moving bright cyan/amber scan bar
                    px[0] = 245u;
                    px[1] = 215u;
                    px[2] = 70u;
                    px[3] = 255u;
                } else {
                    const uint8_t r = static_cast<uint8_t>(std::min<uint32_t>(255u, base_r + (x * 48u) / std::max<uint32_t>(1u, w)));
                    px[0] = base_b;
                    px[1] = grad_g;
                    px[2] = r;
                    px[3] = 255u;
                }
            }
        }
    }
}

DCOMP_API DcompResult dcomp_synth_underlay_create(
    DcompWindow* win,
    uint32_t width_px,
    uint32_t height_px,
    DcompSyntheticUnderlay** out_synth
) {
    if (!win || !out_synth || !win->shm || !win->display) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_synth = nullptr;

    auto* synth = new (std::nothrow) DcompSyntheticUnderlay();
    if (!synth) return DCOMP_ERR_OUT_OF_MEMORY;

    synth->owner_window = win;
    synth->display = win->display;
    synth->shm = win->shm;
    synth->width = std::max<uint32_t>(1u, width_px);
    synth->height = std::max<uint32_t>(1u, height_px);

    if (!wl_shm_create_buffer(synth->shm, synth->width, synth->height, synth->buffers[0]) ||
        !wl_shm_create_buffer(synth->shm, synth->width, synth->height, synth->buffers[1])) {
        wl_shm_destroy_buffer(synth->buffers[0]);
        wl_shm_destroy_buffer(synth->buffers[1]);
        delete synth;
        return DCOMP_ERR_OUT_OF_MEMORY;
    }

    synth->last_bgra.resize(static_cast<size_t>(synth->width) * synth->height * 4u, 0);
    {
        std::lock_guard<std::mutex> glock(g_wl_state.mutex);
        g_wl_state.active_synths.insert(synth);
    }
    g_wl_state.live_synths.fetch_add(1, std::memory_order_relaxed);
    *out_synth = synth;
    return DCOMP_OK;
}

DCOMP_API void dcomp_synth_underlay_destroy(DcompSyntheticUnderlay* synth) {
    if (!synth) return;
    {
        std::lock_guard<std::mutex> glock(g_wl_state.mutex);
        g_wl_state.active_synths.erase(synth);
    }
    {
        std::lock_guard<std::mutex> lock(synth->mutex);
        if (synth->attached_plane && synth->attached_plane->synth == synth) {
            synth->attached_plane->synth = nullptr;
            if (synth->attached_surface) {
                wl_surface_attach(synth->attached_surface, nullptr, 0, 0);
                wl_surface_commit(synth->attached_surface);
            }
        }
        synth->attached_plane = nullptr;
        synth->attached_surface = nullptr;
        synth->attached_visible = false;
        synth->magic = 0;
        wl_shm_destroy_buffer(synth->buffers[0]);
        wl_shm_destroy_buffer(synth->buffers[1]);
        synth->last_bgra.clear();
    }
    g_wl_state.live_synths.fetch_sub(1, std::memory_order_relaxed);
    delete synth;
}

DCOMP_API uint64_t dcomp_synth_underlay_get_swapchain(DcompSyntheticUnderlay* synth) {
    if (!synth) return 0;
    return ptr_to_u64(synth);
}

DCOMP_API DcompResult dcomp_synth_underlay_resize(DcompSyntheticUnderlay* synth, uint32_t width_px, uint32_t height_px) {
    if (!synth) return DCOMP_ERR_INVALID_ARG;
    const uint32_t w = std::max<uint32_t>(1u, width_px);
    const uint32_t h = std::max<uint32_t>(1u, height_px);
    float phase = 0.0f;
    DcompPlane* attached = nullptr;
    {
        std::lock_guard<std::mutex> lock(synth->mutex);
        if (synth->width == w && synth->height == h) {
            return DCOMP_OK;
        }
        if (!wl_shm_create_buffer(synth->shm, w, h, synth->buffers[0]) ||
            !wl_shm_create_buffer(synth->shm, w, h, synth->buffers[1])) {
            return DCOMP_ERR_OUT_OF_MEMORY;
        }
        synth->width = w;
        synth->height = h;
        synth->front_idx = 0;
        synth->last_bgra.resize(static_cast<size_t>(w) * h * 4u);
        phase = synth->last_phase_seconds;
        attached = synth->attached_plane;
    }
    if (attached) {
        apply_plane_geometry(attached);
    }
    return dcomp_synth_underlay_render_frame(synth, phase);
}

DCOMP_API DcompResult dcomp_synth_underlay_render_frame(DcompSyntheticUnderlay* synth, float phase_seconds) {
    if (!synth || !std::isfinite(phase_seconds)) return DCOMP_ERR_INVALID_ARG;

    std::lock_guard<std::mutex> lock(synth->mutex);
    synth->last_phase_seconds = phase_seconds;

    int target_idx = 1 - synth->front_idx;
    if (synth->buffers[target_idx].busy && !synth->buffers[synth->front_idx].busy) {
        target_idx = synth->front_idx;
    }
    WlShmBuffer& buf = synth->buffers[target_idx];
    if (!buf.data || !buf.buffer) return DCOMP_ERR_INVALID_ARG;

    draw_synthetic_bgra(static_cast<uint8_t*>(buf.data), buf.width, buf.height, phase_seconds);
    const size_t bytes = static_cast<size_t>(buf.width) * buf.height * 4u;
    if (synth->last_bgra.size() != bytes) {
        synth->last_bgra.resize(bytes);
    }
    std::memcpy(synth->last_bgra.data(), buf.data, bytes);

    synth->front_idx = target_idx;
    if (synth->attached_surface && synth->attached_visible) {
        buf.busy = true;
        wl_surface_attach(synth->attached_surface, buf.buffer, 0, 0);
        wl_surface_damage_buffer(
            synth->attached_surface,
            0, 0,
            static_cast<int32_t>(buf.width),
            static_cast<int32_t>(buf.height)
        );
        wl_surface_commit(synth->attached_surface);
        if (synth->display) {
            wl_display_flush(synth->display);
        }
    }

    synth->present_count.fetch_add(1, std::memory_order_relaxed);
    return DCOMP_OK;
}

DCOMP_API uint64_t dcomp_synth_underlay_get_present_count(DcompSyntheticUnderlay* synth) {
    return synth ? synth->present_count.load(std::memory_order_relaxed) : 0;
}
