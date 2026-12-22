#include "wl_host_internal.h"

#include <sys/mman.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <new>

bool wl_shm_create_buffer(wl_shm* shm, uint32_t width, uint32_t height, WlShmBuffer& out) {
    wl_shm_destroy_buffer(out);
    if (!shm || width == 0 || height == 0) return false;
    const uint64_t size64 = static_cast<uint64_t>(width) * height * 4ull;
    if (size64 > 256ull * 1024ull * 1024ull) return false;
    const size_t size = static_cast<size_t>(size64);

    const int fd = memfd_create("compose-dcomp-shm", MFD_CLOEXEC);
    if (fd < 0) return false;
    if (ftruncate(fd, static_cast<off_t>(size)) < 0) {
        close(fd);
        return false;
    }
    void* data = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (data == MAP_FAILED) {
        close(fd);
        return false;
    }

    // The buffer keeps the pool's storage alive, so neither the pool nor the fd is needed afterwards.
    wl_shm_pool* pool = wl_shm_create_pool(shm, fd, static_cast<int32_t>(size));
    out.buffer = wl_shm_pool_create_buffer(
        pool, 0, static_cast<int32_t>(width), static_cast<int32_t>(height),
        static_cast<int32_t>(width * 4u), WL_SHM_FORMAT_ARGB8888
    );
    wl_shm_pool_destroy(pool);
    close(fd);
    out.data = data;
    out.size_bytes = size;
    return true;
}

void wl_shm_destroy_buffer(WlShmBuffer& buf) {
    if (buf.buffer) wl_buffer_destroy(buf.buffer);
    if (buf.data) munmap(buf.data, buf.size_bytes);
    buf = {};
}

// Holds both surfaces' commits until the next parent commit. The content subsurface needs its own sync flag:
// wlroots does not release a nested surface's cached commit when only its parent goes sync -> desync.
static void begin_geometry_change(DcompPlane* plane) {
    if (plane->awaiting_parent_commit) return;
    plane->awaiting_parent_commit = true;
    wl_subsurface_set_sync(plane->container_subsurface);
    wl_subsurface_set_sync(plane->content_subsurface);
}

// sway does not repaint by itself what a plane covered when only its container unmaps or a viewport changes.
static void damage_plane_area(DcompWindow* win, const WlPlaneGeometry& geo) {
    if (geo.visible) wl_surface_damage(win->surface, geo.x, geo.y, geo.w, geo.h);
}

static void apply_plane_geometry(DcompPlane* plane) {
    if (!plane->owner) return;
    WlPlaneGeometry geo;
    if (plane->visible && plane->has_bounds) {
        geo = wl_plane_geometry(plane->bounds, plane->clip, plane->content_w, plane->content_h, plane->owner->dpi_scale);
    }
    if (geo == plane->applied) return;

    begin_geometry_change(plane);
    damage_plane_area(plane->owner, plane->applied);
    damage_plane_area(plane->owner, geo);
    if (geo.visible) {
        wl_subsurface_set_position(plane->container_subsurface, geo.x, geo.y);
        if (plane->content_viewport) {
            wp_viewport_set_destination(plane->content_viewport, geo.w, geo.h);
            wp_viewport_set_source(plane->content_viewport, geo.src_x, geo.src_y, geo.src_w, geo.src_h);
        }
    }
    if (geo.visible != plane->applied.visible) {
        wl_surface_attach(plane->container, geo.visible ? plane->owner->plane_container_buffer.buffer : nullptr, 0, 0);
        wl_surface_damage(plane->container, 0, 0, 1, 1);
    }
    plane->applied = geo;
}

static std::vector<DcompPlane*>& planes_of_layer(DcompWindow* win, DcompPlaneLayer layer) {
    return layer == DCOMP_PLANE_OVERLAY ? win->overlay_planes : win->underlay_planes;
}

static void restack_planes(DcompWindow* win) {
    wl_surface* anchor = win->surface;
    for (auto it = win->underlay_planes.rbegin(); it != win->underlay_planes.rend(); ++it) {
        wl_subsurface_place_below((*it)->container_subsurface, anchor);
        anchor = (*it)->container;
    }
    anchor = win->surface;
    for (DcompPlane* p : win->overlay_planes) {
        wl_subsurface_place_above(p->container_subsurface, anchor);
        anchor = p->container;
    }
}

void wl_planes_reposition_all(DcompWindow* win) {
    for (DcompPlane* p : win->underlay_planes) apply_plane_geometry(p);
    for (DcompPlane* p : win->overlay_planes) apply_plane_geometry(p);
}

// The container's cached commit carries the content's one to the parent commit. It must happen only once per parent
// commit: released KWin versions (6.3 to at least 6.6) freeze the window when a second one brings another content commit.
void wl_planes_before_parent_commit(DcompWindow* win) {
    auto commit = [](DcompPlane* p) {
        if (p->awaiting_parent_commit) wl_surface_commit(p->container);
    };
    for (DcompPlane* p : win->underlay_planes) commit(p);
    for (DcompPlane* p : win->overlay_planes) commit(p);
}

void wl_planes_after_parent_commit(DcompWindow* win) {
    auto resume = [](DcompPlane* p) {
        if (!p->awaiting_parent_commit) return;
        p->awaiting_parent_commit = false;
        wl_subsurface_set_desync(p->container_subsurface);
        wl_subsurface_set_desync(p->content_subsurface);
    };
    for (DcompPlane* p : win->underlay_planes) resume(p);
    for (DcompPlane* p : win->overlay_planes) resume(p);
}

static void release_plane_surfaces(DcompPlane* plane) {
    if (plane->content_viewport) wp_viewport_destroy(plane->content_viewport);
    wl_subsurface_destroy(plane->content_subsurface);
    wl_surface_destroy(plane->content);
    wl_subsurface_destroy(plane->container_subsurface);
    wl_surface_destroy(plane->container);
    plane->content_viewport = nullptr;
    plane->content_subsurface = nullptr;
    plane->content = nullptr;
    plane->container_subsurface = nullptr;
    plane->container = nullptr;
    plane->owner = nullptr;
}

void wl_planes_orphan_all(DcompWindow* win) {
    for (DcompPlane* p : win->underlay_planes) release_plane_surfaces(p);
    for (DcompPlane* p : win->overlay_planes) release_plane_surfaces(p);
    win->underlay_planes.clear();
    win->overlay_planes.clear();
    wl_shm_destroy_buffer(win->plane_container_buffer);
}

// ---- Public Plane C ABI ----

DCOMP_API DcompResult dcomp_plane_create(DcompWindow* win, int32_t layer, int32_t z_order, DcompPlane** out_plane) {
    if (!win || !out_plane || !win->compositor || !win->subcompositor || !win->surface) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_plane = nullptr;
    // A subsurface is only shown while its parent has a buffer, so the container needs one (transparent, zero-filled).
    if (!win->plane_container_buffer.buffer && !wl_shm_create_buffer(win->shm, 1, 1, win->plane_container_buffer)) {
        return DCOMP_ERR_OUT_OF_MEMORY;
    }
    auto* plane = new (std::nothrow) DcompPlane();
    if (!plane) return DCOMP_ERR_OUT_OF_MEMORY;

    plane->owner = win;
    plane->layer = (layer == DCOMP_PLANE_OVERLAY) ? DCOMP_PLANE_OVERLAY : DCOMP_PLANE_UNDERLAY;
    plane->z_order = z_order;
    plane->container = wl_compositor_create_surface(win->compositor);
    plane->content = wl_compositor_create_surface(win->compositor);
    plane->container_subsurface = wl_subcompositor_get_subsurface(win->subcompositor, plane->container, win->surface);
    plane->content_subsurface = wl_subcompositor_get_subsurface(win->subcompositor, plane->content, plane->container);
    wl_subsurface_set_desync(plane->container_subsurface);
    wl_subsurface_set_desync(plane->content_subsurface);
    if (win->viewporter) {
        plane->content_viewport = wp_viewporter_get_viewport(win->viewporter, plane->content);
    }

    // Pointer and touch input always goes to the Compose surface. The content surface latches this pending state
    // with the renderer's first commit.
    wl_region* no_input = wl_compositor_create_region(win->compositor);
    wl_surface_set_input_region(plane->container, no_input);
    wl_surface_set_input_region(plane->content, no_input);
    wl_region_destroy(no_input);

    auto& planes = planes_of_layer(win, plane->layer);
    planes.insert(
        std::upper_bound(planes.begin(), planes.end(), z_order, [](int32_t z, const DcompPlane* p) { return z < p->z_order; }),
        plane
    );
    restack_planes(win);

    ++g_wl_state.live_planes;
    *out_plane = plane;
    return DCOMP_OK;
}

DCOMP_API void dcomp_plane_destroy(DcompPlane* plane) {
    if (!plane) return;
    if (plane->owner) {
        std::erase(planes_of_layer(plane->owner, plane->layer), plane);
        damage_plane_area(plane->owner, plane->applied);
        release_plane_surfaces(plane);
    }
    --g_wl_state.live_planes;
    delete plane;
}

DCOMP_API DcompResult dcomp_plane_set_content_size(DcompPlane* plane, uint32_t width_px, uint32_t height_px) {
    // wl_fixed_t holds 23 integer bits.
    constexpr uint32_t kMax = (1u << 23) - 1u;
    if (!plane || (width_px == 0) != (height_px == 0) || width_px > kMax || height_px > kMax) {
        return DCOMP_ERR_INVALID_ARG;
    }
    plane->content_w = width_px;
    plane->content_h = height_px;
    apply_plane_geometry(plane);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_plane_set_bounds(
    DcompPlane* plane,
    float x,
    float y,
    float width,
    float height,
    float clip_left,
    float clip_top,
    float clip_right,
    float clip_bottom
) {
    if (!plane) return DCOMP_ERR_INVALID_ARG;
    for (float v : {x, y, width, height, clip_left, clip_top, clip_right, clip_bottom}) {
        if (!std::isfinite(v)) return DCOMP_ERR_INVALID_ARG;
    }
    plane->bounds = {x, y, x + width, y + height};
    plane->clip = {clip_left, clip_top, clip_right, clip_bottom};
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
    return plane ? ptr_to_u64(plane->content) : 0;
}
