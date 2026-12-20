#include "wl_host_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/input-event-codes.h>
#include <poll.h>
#include <spawn.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <xkbcommon/xkbcommon-keysyms.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>

extern char** environ;

// ---- Monotonic time & UTF-16 <-> UTF-8 helpers ----

uint64_t wl_now_ms() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000ull + static_cast<uint64_t>(ts.tv_nsec) / 1000000ull;
}

std::string utf16_to_utf8(const uint16_t* str, int32_t max_chars) {
    std::string out;
    if (!str) return out;
    size_t i = 0;
    while (max_chars < 0 || static_cast<int32_t>(i) < max_chars) {
        uint16_t ch = str[i++];
        if (ch == 0 && max_chars < 0) break;
        uint32_t cp = ch;
        if (ch >= 0xD800u && ch <= 0xDBFFu) {
            if ((max_chars < 0 || static_cast<int32_t>(i) < max_chars) &&
                str[i] >= 0xDC00u && str[i] <= 0xDFFFu) {
                uint16_t lo = str[i++];
                cp = 0x10000u + ((static_cast<uint32_t>(ch - 0xD800u) << 10) | static_cast<uint32_t>(lo - 0xDC00u));
            } else {
                cp = 0xFFFDu; // Lone high surrogate -> replacement character (valid UTF-8)
            }
        } else if (ch >= 0xDC00u && ch <= 0xDFFFu) {
            cp = 0xFFFDu; // Lone low surrogate -> replacement character (valid UTF-8)
        }
        if (cp < 0x80u) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800u) {
            out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp < 0x10000u) {
            out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else {
            out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        }
    }
    return out;
}

std::vector<uint16_t> utf8_to_utf16(const std::string& s) {
    std::vector<uint16_t> out;
    out.reserve(s.size());
    size_t i = 0;
    const size_t n = s.size();
    auto is_cont = [](uint8_t b) { return (b & 0xC0u) == 0x80u; };
    while (i < n) {
        uint32_t cp = 0xFFFDu;
        const uint8_t b0 = static_cast<uint8_t>(s[i]);
        if ((b0 & 0x80u) == 0) {
            cp = b0;
            i += 1;
        } else if ((b0 & 0xE0u) == 0xC0u && i + 1 < n && is_cont(static_cast<uint8_t>(s[i + 1]))) {
            uint32_t v = ((b0 & 0x1Fu) << 6) | (static_cast<uint8_t>(s[i + 1]) & 0x3Fu);
            if (v >= 0x80u) { cp = v; i += 2; } else { i += 1; }
        } else if ((b0 & 0xF0u) == 0xE0u && i + 2 < n &&
                   is_cont(static_cast<uint8_t>(s[i + 1])) && is_cont(static_cast<uint8_t>(s[i + 2]))) {
            uint32_t v = ((b0 & 0x0Fu) << 12) |
                         ((static_cast<uint8_t>(s[i + 1]) & 0x3Fu) << 6) |
                         (static_cast<uint8_t>(s[i + 2]) & 0x3Fu);
            if (v >= 0x800u && !(v >= 0xD800u && v <= 0xDFFFu)) { cp = v; i += 3; } else { i += 1; }
        } else if ((b0 & 0xF8u) == 0xF0u && i + 3 < n &&
                   is_cont(static_cast<uint8_t>(s[i + 1])) &&
                   is_cont(static_cast<uint8_t>(s[i + 2])) &&
                   is_cont(static_cast<uint8_t>(s[i + 3]))) {
            uint32_t v = ((b0 & 0x07u) << 18) |
                         ((static_cast<uint8_t>(s[i + 1]) & 0x3Fu) << 12) |
                         ((static_cast<uint8_t>(s[i + 2]) & 0x3Fu) << 6) |
                         (static_cast<uint8_t>(s[i + 3]) & 0x3Fu);
            if (v >= 0x10000u && v <= 0x10FFFFu) { cp = v; i += 4; } else { i += 1; }
        } else {
            i += 1;
        }
        if (cp <= 0xFFFFu) {
            out.push_back(static_cast<uint16_t>(cp));
        } else {
            cp -= 0x10000u;
            out.push_back(static_cast<uint16_t>(0xD800u + (cp >> 10)));
            out.push_back(static_cast<uint16_t>(0xDC00u + (cp & 0x3FFu)));
        }
    }
    return out;
}

void wl_emit_event(DcompWindow* win, const DcompEvent& ev) {
    if (!win || !win->on_event) return;
    DcompEvent copy = ev;
    if (copy.timestamp_ms == 0) {
        copy.timestamp_ms = wl_now_ms();
    }
    win->on_event(win->user_data, &copy);
}

// ---- XKB key identity & modifier helpers live in wl_keymap.h ----

// ---- Cursor helper ----

static uint32_t cursor_id_to_wp_shape(int32_t cursor_id) {
    switch (cursor_id) {
        case DCOMP_CURSOR_IBEAM:     return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_TEXT;
        case DCOMP_CURSOR_HAND:      return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_POINTER;
        case DCOMP_CURSOR_CROSS:     return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_CROSSHAIR;
        case DCOMP_CURSOR_WAIT:      return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_WAIT;
        case DCOMP_CURSOR_SIZE_NS:   return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_NS_RESIZE;
        case DCOMP_CURSOR_SIZE_WE:   return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_EW_RESIZE;
        case DCOMP_CURSOR_SIZE_NWSE: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_NWSE_RESIZE;
        case DCOMP_CURSOR_SIZE_NESW: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_NESW_RESIZE;
        case DCOMP_CURSOR_SIZE_ALL:  return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_ALL_SCROLL;
        case DCOMP_CURSOR_NO:        return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_NOT_ALLOWED;
        default:                     return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_DEFAULT;
    }
}

static const char* cursor_id_to_theme_name(int32_t cursor_id) {
    switch (cursor_id) {
        case DCOMP_CURSOR_IBEAM:     return "xterm";
        case DCOMP_CURSOR_HAND:      return "hand2";
        case DCOMP_CURSOR_CROSS:     return "crosshair";
        case DCOMP_CURSOR_WAIT:      return "watch";
        case DCOMP_CURSOR_SIZE_NS:   return "sb_v_double_arrow";
        case DCOMP_CURSOR_SIZE_WE:   return "sb_h_double_arrow";
        case DCOMP_CURSOR_SIZE_NWSE: return "bd_double_arrow";
        case DCOMP_CURSOR_SIZE_NESW: return "fd_double_arrow";
        case DCOMP_CURSOR_SIZE_ALL:  return "fleur";
        case DCOMP_CURSOR_NO:        return "not-allowed";
        default:                     return "left_ptr";
    }
}

void wl_window_update_cursor(DcompWindow* win) {
    if (!win || !win->pointer || !win->pointer_inside) return;

    if (win->cursor_id == DCOMP_CURSOR_NONE) {
        // Wayland spec: attaching a NULL surface hides the pointer across all compositors
        wl_pointer_set_cursor(win->pointer, win->pointer_enter_serial, nullptr, 0, 0);
        return;
    }

    if (win->cursor_shape_dev) {
        wp_cursor_shape_device_v1_set_shape(
            win->cursor_shape_dev,
            win->pointer_enter_serial,
            cursor_id_to_wp_shape(win->cursor_id)
        );
        return;
    }

    const int32_t int_scale = std::max<int32_t>(1, static_cast<int32_t>(std::ceil(win->dpi_scale)));
    if ((!win->cursor_theme || win->cursor_theme_scale != int_scale) && win->shm) {
        if (win->cursor_theme) {
            wl_cursor_theme_destroy(win->cursor_theme);
            win->cursor_theme = nullptr;
        }
        win->cursor_theme = wl_cursor_theme_load(nullptr, 24 * int_scale, win->shm);
        win->cursor_theme_scale = int_scale;
    }
    if (!win->cursor_surface && win->compositor) {
        win->cursor_surface = wl_compositor_create_surface(win->compositor);
    }
    if (!win->cursor_theme || !win->cursor_surface) return;

    wl_cursor* cur = wl_cursor_theme_get_cursor(win->cursor_theme, cursor_id_to_theme_name(win->cursor_id));
    if (!cur) cur = wl_cursor_theme_get_cursor(win->cursor_theme, "default");
    if (!cur || cur->image_count == 0) return;

    wl_cursor_image* img = cur->images[0];
    wl_buffer* buf = wl_cursor_image_get_buffer(img);
    if (!buf) return;

    wl_pointer_set_cursor(
        win->pointer,
        win->pointer_enter_serial,
        win->cursor_surface,
        static_cast<int32_t>(img->hotspot_x) / int_scale,
        static_cast<int32_t>(img->hotspot_y) / int_scale
    );
    wl_surface_set_buffer_scale(win->cursor_surface, int_scale);
    wl_surface_attach(win->cursor_surface, buf, 0, 0);
    wl_surface_damage_buffer(win->cursor_surface, 0, 0, static_cast<int32_t>(img->width), static_cast<int32_t>(img->height));
    wl_surface_commit(win->cursor_surface);
}

// ---- Scale / Resize reconciliation ----

static void update_surface_scale_and_size(DcompWindow* win, float new_scale, bool emit_dpi) {
    if (!win || new_scale <= 0.0f) return;
    const bool scale_changed = std::fabs(win->dpi_scale - new_scale) > 0.001f;
    win->dpi_scale = new_scale;

    const uint32_t new_w_px = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(win->logical_width * win->dpi_scale)));
    const uint32_t new_h_px = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(win->logical_height * win->dpi_scale)));
    const bool px_changed = (new_w_px != win->width_px || new_h_px != win->height_px);
    win->width_px = new_w_px;
    win->height_px = new_h_px;

    if (scale_changed && emit_dpi) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_DPI_CHANGED;
        ev.i0 = static_cast<int32_t>(new_w_px);
        ev.i1 = static_cast<int32_t>(new_h_px);
        ev.i2 = static_cast<int32_t>(std::lround(96.0f * win->dpi_scale));
        ev.i3 = ev.i2;
        ev.f0 = win->dpi_scale;
        wl_emit_event(win, ev);
    }

    if ((px_changed || scale_changed) && win->configured && win->egl_valid) {
        win->last_notified_width_px = win->width_px;
        win->last_notified_height_px = win->height_px;
        win->last_notified_dpi_scale = win->dpi_scale;
        if (win->on_sync_resize) {
            win->on_sync_resize(win->user_data, win->width_px, win->height_px, win->dpi_scale);
        } else {
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_RESIZED;
            ev.i0 = static_cast<int32_t>(win->width_px);
            ev.i1 = static_cast<int32_t>(win->height_px);
            ev.f0 = win->dpi_scale;
            wl_emit_event(win, ev);
        }
    }
}

static void refresh_fallback_integer_scale(DcompWindow* win) {
    if (!win || win->has_fractional_scale) return;
    int32_t max_scale = 1;
    for (wl_output* entered : win->entered_outputs) {
        for (const auto& info : win->outputs) {
            if (info.output == entered && info.scale > max_scale) {
                max_scale = info.scale;
            }
        }
    }
    update_surface_scale_and_size(win, static_cast<float>(max_scale), true);
}

// ---- Wayland output listener ----

static void output_geometry(void*, wl_output*, int32_t, int32_t, int32_t, int32_t, int32_t, const char*, const char*, int32_t) {}
static void output_mode(void*, wl_output*, uint32_t, int32_t, int32_t, int32_t) {}
static void output_done(void* data, wl_output*) {
    refresh_fallback_integer_scale(static_cast<DcompWindow*>(data));
}
static void output_scale(void* data, wl_output* output, int32_t factor) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    for (auto& info : win->outputs) {
        if (info.output == output) {
            info.scale = std::max<int32_t>(1, factor);
            break;
        }
    }
}
static void output_name(void*, wl_output*, const char*) {}
static void output_description(void*, wl_output*, const char*) {}

static const wl_output_listener kOutputListener = {
    .geometry = output_geometry,
    .mode = output_mode,
    .done = output_done,
    .scale = output_scale,
    .name = output_name,
    .description = output_description,
};

// ---- wl_surface enter/leave ----

static void surface_enter(void* data, wl_surface*, wl_output* output) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || !output) return;
    if (std::find(win->entered_outputs.begin(), win->entered_outputs.end(), output) == win->entered_outputs.end()) {
        win->entered_outputs.push_back(output);
    }
    refresh_fallback_integer_scale(win);
}
static void surface_leave(void* data, wl_surface*, wl_output* output) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || !output) return;
    win->entered_outputs.erase(
        std::remove(win->entered_outputs.begin(), win->entered_outputs.end(), output),
        win->entered_outputs.end()
    );
    refresh_fallback_integer_scale(win);
}
static void surface_preferred_buffer_scale(void* data, wl_surface*, int32_t factor) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || win->has_fractional_scale) return;
    if (factor > 0) {
        update_surface_scale_and_size(win, static_cast<float>(factor), true);
    }
}
static void surface_preferred_buffer_transform(void*, wl_surface*, uint32_t) {}

static const wl_surface_listener kSurfaceListener = {
    .enter = surface_enter,
    .leave = surface_leave,
    .preferred_buffer_scale = surface_preferred_buffer_scale,
    .preferred_buffer_transform = surface_preferred_buffer_transform,
};

// ---- wp_fractional_scale_v1 listener ----

static void fractional_scale_preferred(void* data, wp_fractional_scale_v1*, uint32_t scale120) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || scale120 == 0) return;
    win->has_fractional_scale = true;
    const float scale = static_cast<float>(scale120) / 120.0f;
    update_surface_scale_and_size(win, scale, true);
}

static const wp_fractional_scale_v1_listener kFractionalScaleListener = {
    .preferred_scale = fractional_scale_preferred,
};

// ---- xdg_wm_base / xdg_surface / xdg_toplevel listeners ----

static void xdg_wm_base_ping(void*, xdg_wm_base* base, uint32_t serial) {
    xdg_wm_base_pong(base, serial);
}

static const xdg_wm_base_listener kXdgWmBaseListener = {
    .ping = xdg_wm_base_ping,
};

static void xdg_toplevel_configure(void* data, xdg_toplevel*, int32_t width, int32_t height, wl_array* states) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->pending_w = width;
    win->pending_h = height;
    win->pending_maximized = false;
    win->pending_fullscreen = false;
    win->pending_resizing = false;
    win->pending_activated = false;

    if (states) {
        auto* p = static_cast<uint32_t*>(states->data);
        const size_t count = states->size / sizeof(uint32_t);
        for (size_t i = 0; i < count; ++i) {
            switch (p[i]) {
                case XDG_TOPLEVEL_STATE_MAXIMIZED:  win->pending_maximized = true; break;
                case XDG_TOPLEVEL_STATE_FULLSCREEN: win->pending_fullscreen = true; break;
                case XDG_TOPLEVEL_STATE_RESIZING:   win->pending_resizing = true; break;
                case XDG_TOPLEVEL_STATE_ACTIVATED:  win->pending_activated = true; break;
                default: break;
            }
        }
    }
}

static void xdg_toplevel_close(void* data, xdg_toplevel*) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_CLOSE_REQUESTED;
    wl_emit_event(win, ev);
}

static void xdg_toplevel_configure_bounds(void*, xdg_toplevel*, int32_t, int32_t) {}
static void xdg_toplevel_wm_capabilities(void*, xdg_toplevel*, wl_array*) {}

static const xdg_toplevel_listener kXdgToplevelListener = {
    .configure = xdg_toplevel_configure,
    .close = xdg_toplevel_close,
    .configure_bounds = xdg_toplevel_configure_bounds,
    .wm_capabilities = xdg_toplevel_wm_capabilities,
};

static int32_t wl_current_confirmed_mode(const DcompWindow* win) {
    if (!win) return DCOMP_PLACEMENT_NORMAL;
    if (win->fullscreen) return DCOMP_PLACEMENT_FULLSCREEN;
    if (win->maximized) return DCOMP_PLACEMENT_MAXIMIZED;
    return DCOMP_PLACEMENT_NORMAL;
}

static void xdg_surface_configure(void* data, xdg_surface* xdg_surf, uint32_t serial) {
    auto* win = static_cast<DcompWindow*>(data);
    xdg_surface_ack_configure(xdg_surf, serial);
    if (!win) return;

    const bool was_configured = win->configured;
    const bool was_awaiting_remap = win->awaiting_remap_configure;
    win->configured = true;
    win->awaiting_remap_configure = false;
    const bool live_transition = was_configured || was_awaiting_remap;

    // Apply pending zxdg_toplevel_decoration_v1 mode atomically with xdg_surface.configure
    if (win->has_pending_decoration) {
        win->has_pending_decoration = false;
        if (win->decorated && win->decoration_mode != win->pending_decoration_mode) {
            win->decoration_mode = win->pending_decoration_mode;
            if (live_transition) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_DECORATION_CHANGED;
                ev.i0 = win->decoration_mode;
                wl_emit_event(win, ev);
            }
        }
    }

    const bool was_resizing = win->in_resize;
    win->in_resize = win->pending_resizing;
    if (!was_resizing && win->in_resize) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_ENTER_SIZE_MOVE;
        wl_emit_event(win, ev);
    } else if (was_resizing && !win->in_resize) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_EXIT_SIZE_MOVE;
        wl_emit_event(win, ev);
    }

    const bool was_minimized = win->minimized || win->pending_minimize_after_map;
    const bool was_maximized = win->maximized;
    const bool was_fullscreen = win->fullscreen;
    const bool min_restored = was_minimized && (win->pending_activated || win->pending_maximized || win->pending_fullscreen);
    const bool state_changed =
        (was_maximized != win->pending_maximized) ||
        (was_fullscreen != win->pending_fullscreen) ||
        min_restored;

    // Preserve normal logical size right before entering maximized/fullscreen so exiting back to
    // Normal when the compositor sends 0x0 ("client decides") restores the exact saved normal size.
    if (!was_maximized && !was_fullscreen && (win->pending_maximized || win->pending_fullscreen) &&
        win->logical_width > 0 && win->logical_height > 0) {
        win->saved_normal_logical_w = win->logical_width;
        win->saved_normal_logical_h = win->logical_height;
    }

    win->maximized = win->pending_maximized;
    win->fullscreen = win->pending_fullscreen;
    if (min_restored) {
        win->minimized = false;
        win->pending_minimize_after_map = false;
    }
    if (state_changed && live_transition) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_STATE_CHANGED;
        ev.i0 = wl_current_confirmed_mode(win);
        wl_emit_event(win, ev);
    }

    if (win->pending_w > 0 && win->pending_h > 0) {
        win->logical_width = static_cast<uint32_t>(win->pending_w);
        win->logical_height = static_cast<uint32_t>(win->pending_h);
        if (!win->maximized && !win->fullscreen) {
            win->saved_normal_logical_w = win->logical_width;
            win->saved_normal_logical_h = win->logical_height;
        }
    } else if ((was_maximized || was_fullscreen) && !win->maximized && !win->fullscreen &&
               win->saved_normal_logical_w > 0 && win->saved_normal_logical_h > 0) {
        // Compositor returned 0x0 on exit from maximized/fullscreen -> restore saved normal size.
        win->logical_width = win->saved_normal_logical_w;
        win->logical_height = win->saved_normal_logical_h;
    }

    const uint32_t new_px_w = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(win->logical_width * win->dpi_scale)));
    const uint32_t new_px_h = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(win->logical_height * win->dpi_scale)));
    win->width_px = new_px_w;
    win->height_px = new_px_h;
    xdg_surface_set_window_geometry(
        xdg_surf, 0, 0,
        static_cast<int32_t>(win->logical_width),
        static_cast<int32_t>(win->logical_height)
    );

    // Reconcile both pixel dimensions AND any scale change that occurred while unconfigured/hidden.
    const bool metrics_changed =
        (win->width_px != win->last_notified_width_px) ||
        (win->height_px != win->last_notified_height_px) ||
        (std::fabs(win->dpi_scale - win->last_notified_dpi_scale) > 0.001f);

    bool notified_resize = false;
    if (metrics_changed && live_transition && win->egl_valid) {
        win->last_notified_width_px = win->width_px;
        win->last_notified_height_px = win->height_px;
        win->last_notified_dpi_scale = win->dpi_scale;
        notified_resize = true;
        if (win->on_sync_resize) {
            win->on_sync_resize(win->user_data, win->width_px, win->height_px, win->dpi_scale);
        } else {
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_RESIZED;
            ev.i0 = static_cast<int32_t>(win->width_px);
            ev.i1 = static_cast<int32_t>(win->height_px);
            ev.f0 = win->dpi_scale;
            wl_emit_event(win, ev);
        }
    }

    if (was_awaiting_remap && !notified_resize) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_WAKE;
        wl_emit_event(win, ev);
    }
}

static const xdg_surface_listener kXdgSurfaceListener = {
    .configure = xdg_surface_configure,
};

static void decoration_configure(void* data, zxdg_toplevel_decoration_v1*, uint32_t mode) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || !win->decorated) return;
    // Double-buffered per xdg-decoration-unstable-v1: latch and apply on next xdg_surface.configure
    win->pending_decoration_mode = (mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE)
        ? DCOMP_DECORATION_CLIENT_SIDE
        : DCOMP_DECORATION_SERVER_SIDE;
    win->has_pending_decoration = true;
}
static const zxdg_toplevel_decoration_v1_listener kDecorationListener = {
    .configure = decoration_configure,
};

// ---- wl_pointer listener ----

static void pointer_enter(void* data, wl_pointer*, uint32_t serial, wl_surface* surface, wl_fixed_t sx, wl_fixed_t sy) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || surface != win->surface) return;
    win->pointer_enter_serial = serial;
    win->last_input_serial = serial;
    win->pointer_inside = true;
    win->pointer_x_px = static_cast<float>(wl_fixed_to_double(sx)) * win->dpi_scale;
    win->pointer_y_px = static_cast<float>(wl_fixed_to_double(sy)) * win->dpi_scale;
    wl_window_update_cursor(win);

    DcompEvent ev{};
    ev.type = DCOMP_EVENT_MOUSE_MOVE;
    ev.modifiers = win->modifiers;
    ev.buttons_mask = win->active_mouse_buttons;
    ev.f0 = win->pointer_x_px;
    ev.f1 = win->pointer_y_px;
    wl_emit_event(win, ev);
}

static void pointer_leave(void* data, wl_pointer*, uint32_t serial, wl_surface* surface) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || surface != win->surface) return;
    (void)serial;
    win->pointer_inside = false;
    win->active_pointer_button_serials.clear();
    if (!win->active_gesture_is_touch) {
        win->active_gesture_serial = 0;
    }
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_MOUSE_LEAVE;
    ev.modifiers = win->modifiers;
    ev.buttons_mask = win->active_mouse_buttons;
    ev.f0 = win->pointer_x_px;
    ev.f1 = win->pointer_y_px;
    wl_emit_event(win, ev);
}

static void pointer_motion(void* data, wl_pointer*, uint32_t time_ms, wl_fixed_t sx, wl_fixed_t sy) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->pointer_x_px = static_cast<float>(wl_fixed_to_double(sx)) * win->dpi_scale;
    win->pointer_y_px = static_cast<float>(wl_fixed_to_double(sy)) * win->dpi_scale;

    DcompEvent ev{};
    ev.type = DCOMP_EVENT_MOUSE_MOVE;
    ev.modifiers = win->modifiers;
    ev.buttons_mask = win->active_mouse_buttons;
    ev.f0 = win->pointer_x_px;
    ev.f1 = win->pointer_y_px;
    ev.timestamp_ms = time_ms;
    wl_emit_event(win, ev);
}

static void pointer_button(void* data, wl_pointer*, uint32_t serial, uint32_t time_ms, uint32_t button, uint32_t state) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->last_input_serial = serial;

    int32_t btn_id = -1;
    uint32_t mask = 0;
    switch (button) {
        case BTN_LEFT:   btn_id = DCOMP_MOUSE_BUTTON_PRIMARY;   mask = DCOMP_BTN_PRIMARY;   break;
        case BTN_RIGHT:  btn_id = DCOMP_MOUSE_BUTTON_SECONDARY; mask = DCOMP_BTN_SECONDARY; break;
        case BTN_MIDDLE: btn_id = DCOMP_MOUSE_BUTTON_TERTIARY;  mask = DCOMP_BTN_TERTIARY;  break;
        case BTN_SIDE:   btn_id = DCOMP_MOUSE_BUTTON_BACK;      mask = DCOMP_BTN_BACK;      break;
        case BTN_EXTRA:  btn_id = DCOMP_MOUSE_BUTTON_FORWARD;   mask = DCOMP_BTN_FORWARD;   break;
        default: return;
    }

    const bool down = (state == WL_POINTER_BUTTON_STATE_PRESSED);
    if (down) {
        win->active_mouse_buttons |= mask;
        win->active_pointer_button_serials[button] = serial;
        win->active_gesture_serial = serial;
        win->active_gesture_is_touch = false;
        win->active_gesture_id = static_cast<int32_t>(button);
    } else {
        win->active_mouse_buttons &= ~mask;
        win->active_pointer_button_serials.erase(button);
        if (!win->active_gesture_is_touch && win->active_gesture_id == static_cast<int32_t>(button)) {
            win->active_gesture_serial = 0;
        }
    }

    DcompEvent ev{};
    ev.type = DCOMP_EVENT_MOUSE_BUTTON;
    ev.modifiers = win->modifiers;
    ev.buttons_mask = win->active_mouse_buttons;
    ev.i0 = btn_id;
    ev.i1 = down ? 1 : 0;
    ev.f0 = win->pointer_x_px;
    ev.f1 = win->pointer_y_px;
    ev.timestamp_ms = time_ms;
    wl_emit_event(win, ev);
}

static void pointer_axis(void* data, wl_pointer*, uint32_t time_ms, uint32_t axis, wl_fixed_t value) {
    (void)time_ms;
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || win->wheel_has_v120) return;
    // Wayland vertical positive = scroll down; normalize ~15 logical units per notch (matching Win32)
    const float notches = static_cast<float>(wl_fixed_to_double(value)) / 15.0f;
    if (axis == WL_POINTER_AXIS_VERTICAL_SCROLL) {
        win->wheel_accum_y += notches;
    } else if (axis == WL_POINTER_AXIS_HORIZONTAL_SCROLL) {
        win->wheel_accum_x += notches;
    }
    win->wheel_pending = true;
}

static void pointer_frame(void* data, wl_pointer*) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    if (win->wheel_pending && (win->wheel_accum_x != 0.0f || win->wheel_accum_y != 0.0f)) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_MOUSE_WHEEL;
        ev.modifiers = win->modifiers;
        ev.buttons_mask = win->active_mouse_buttons;
        ev.i1 = 3; // 3 lines per notch default
        ev.f0 = win->pointer_x_px;
        ev.f1 = win->pointer_y_px;
        ev.f2 = win->wheel_accum_x;
        ev.f3 = win->wheel_accum_y;
        wl_emit_event(win, ev);
    }
    win->wheel_accum_x = 0.0f;
    win->wheel_accum_y = 0.0f;
    win->wheel_has_v120 = false;
    win->wheel_pending = false;
}

static void pointer_axis_source(void*, wl_pointer*, uint32_t) {}
static void pointer_axis_stop(void*, wl_pointer*, uint32_t, uint32_t) {}
static void pointer_axis_discrete(void*, wl_pointer*, uint32_t, int32_t) {}
static void pointer_axis_value120(void* data, wl_pointer*, uint32_t axis, int32_t value120) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->wheel_has_v120 = true;
    const float notches = static_cast<float>(value120) / 120.0f;
    if (axis == WL_POINTER_AXIS_VERTICAL_SCROLL) {
        win->wheel_accum_y += notches;
    } else if (axis == WL_POINTER_AXIS_HORIZONTAL_SCROLL) {
        win->wheel_accum_x += notches;
    }
    win->wheel_pending = true;
}
static void pointer_axis_relative_direction(void*, wl_pointer*, uint32_t, uint32_t) {}

static const wl_pointer_listener kPointerListener = {
    .enter = pointer_enter,
    .leave = pointer_leave,
    .motion = pointer_motion,
    .button = pointer_button,
    .axis = pointer_axis,
    .frame = pointer_frame,
    .axis_source = pointer_axis_source,
    .axis_stop = pointer_axis_stop,
    .axis_discrete = pointer_axis_discrete,
    .axis_value120 = pointer_axis_value120,
    .axis_relative_direction = pointer_axis_relative_direction,
};

// ---- wl_keyboard listener ----

static void keyboard_keymap(void* data, wl_keyboard*, uint32_t format, int32_t fd, uint32_t size) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) {
        if (fd >= 0) close(fd);
        return;
    }
    if (format != WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1 || fd < 0 || size == 0) {
        if (fd >= 0) close(fd);
        return;
    }
    char* map = static_cast<char*>(mmap(nullptr, size, PROT_READ, MAP_PRIVATE, fd, 0));
    close(fd);
    if (map == MAP_FAILED) return;

    if (!win->xkb_ctx) {
        win->xkb_ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    }
    xkb_keymap* km = xkb_keymap_new_from_string(
        win->xkb_ctx, map, XKB_KEYMAP_FORMAT_TEXT_V1, XKB_KEYMAP_COMPILE_NO_FLAGS
    );
    munmap(map, size);
    if (!km) return;

    if (win->xkb_st) { xkb_state_unref(win->xkb_st); win->xkb_st = nullptr; }
    if (win->xkb_km) { xkb_keymap_unref(win->xkb_km); win->xkb_km = nullptr; }
    if (win->xkb_compose_st) { xkb_compose_state_unref(win->xkb_compose_st); win->xkb_compose_st = nullptr; }
    if (win->xkb_compose_tbl) { xkb_compose_table_unref(win->xkb_compose_tbl); win->xkb_compose_tbl = nullptr; }
    win->xkb_km = km;
    win->xkb_st = xkb_state_new(km);
    win->pressed_keys.clear();

    const char* locale = std::getenv("LC_ALL");
    if (!locale || !*locale) locale = std::getenv("LC_CTYPE");
    if (!locale || !*locale) locale = std::getenv("LANG");
    if (!locale || !*locale) locale = "C";
    win->xkb_compose_tbl = xkb_compose_table_new_from_locale(win->xkb_ctx, locale, XKB_COMPOSE_COMPILE_NO_FLAGS);
    if (win->xkb_compose_tbl) {
        win->xkb_compose_st = xkb_compose_state_new(win->xkb_compose_tbl, XKB_COMPOSE_STATE_NO_FLAGS);
    }
}

static void keyboard_enter(void* data, wl_keyboard*, uint32_t serial, wl_surface* surface, wl_array*) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || surface != win->surface) return;
    win->last_input_serial = serial;
    win->focused = true;
    if (win->minimized || win->pending_minimize_after_map) {
        win->minimized = false;
        win->pending_minimize_after_map = false;
        DcompEvent st{};
        st.type = DCOMP_EVENT_STATE_CHANGED;
        st.i0 = wl_current_confirmed_mode(win);
        wl_emit_event(win, st);
    }
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_FOCUS_CHANGED;
    ev.i0 = 1;
    ev.modifiers = win->modifiers;
    wl_emit_event(win, ev);
}

static void keyboard_leave(void* data, wl_keyboard*, uint32_t serial, wl_surface* surface) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || surface != win->surface) return;
    (void)serial;
    win->focused = false;
    win->repeat_key = 0;
    win->next_repeat_ms = 0;
    win->pressed_keys.clear();
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_FOCUS_CHANGED;
    ev.i0 = 0;
    ev.modifiers = win->modifiers;
    wl_emit_event(win, ev);
}

static void emit_xkb_key(DcompWindow* win, uint32_t evdev_key, bool down, bool is_repeat, uint32_t time_ms) {
    if (!win || !win->xkb_st) return;
    const xkb_keycode_t kc = evdev_key + 8u;
    xkb_keysym_t sym = XKB_KEY_NoSymbol;
    int32_t loc = DCOMP_KEY_LOC_STANDARD;
    int32_t vk = 0;
    wl_resolve_xkb_key_identity(win->xkb_st, win->pressed_keys, evdev_key, down, is_repeat, sym, vk, loc);

    const bool is_ctrl_or_meta = (win->modifiers & (DCOMP_MOD_CTRL | DCOMP_MOD_META)) != 0;
    const bool is_plain_alt = ((win->modifiers & DCOMP_MOD_ALT) != 0) && ((win->modifiers & DCOMP_MOD_ALT_GRAPH) == 0);

    // Resolve typed Unicode character(s) BEFORE emitting DCOMP_EVENT_KEY so key-down events carry the
    // typed codepoint in `reserved` (matching AWT, fixing AltGr layouts like '[' / ']' on AltGr+8/9).
    std::vector<uint32_t> typed_cps;
    if (down && !is_ctrl_or_meta && !is_plain_alt) {
        bool handled_by_compose = false;
        if (win->xkb_compose_st) {
            if (xkb_compose_state_feed(win->xkb_compose_st, sym) == XKB_COMPOSE_FEED_ACCEPTED) {
                const xkb_compose_status st = xkb_compose_state_get_status(win->xkb_compose_st);
                if (st == XKB_COMPOSE_COMPOSING) {
                    handled_by_compose = true; // Dead key: waiting for follow-up character
                } else if (st == XKB_COMPOSE_COMPOSED) {
                    handled_by_compose = true;
                    char utf8_buf[64]{};
                    const int len = xkb_compose_state_get_utf8(win->xkb_compose_st, utf8_buf, sizeof(utf8_buf));
                    xkb_compose_state_reset(win->xkb_compose_st);
                    if (len > 0) {
                        std::vector<uint16_t> u16 = utf8_to_utf16(std::string(utf8_buf, static_cast<size_t>(len)));
                        for (size_t i = 0; i < u16.size(); ++i) {
                            uint32_t cp = u16[i];
                            if (cp >= 0xD800u && cp <= 0xDBFFu && i + 1 < u16.size() &&
                                u16[i + 1] >= 0xDC00u && u16[i + 1] <= 0xDFFFu) {
                                cp = 0x10000u + (((cp - 0xD800u) << 10) | (u16[++i] - 0xDC00u));
                            }
                            if (cp >= 0x20u && cp != 0x7Fu) {
                                typed_cps.push_back(cp);
                            }
                        }
                    }
                } else if (st == XKB_COMPOSE_CANCELLED) {
                    handled_by_compose = true;
                    xkb_compose_state_reset(win->xkb_compose_st);
                }
            }
        }
        if (!handled_by_compose) {
            const uint32_t cp = xkb_state_key_get_utf32(win->xkb_st, kc);
            if (cp >= 0x20u && cp != 0x7Fu) {
                typed_cps.push_back(cp);
            }
        }
    }

    DcompEvent ev{};
    ev.type = DCOMP_EVENT_KEY;
    ev.modifiers = win->modifiers;
    ev.i0 = vk;
    ev.i1 = static_cast<int32_t>(evdev_key);
    ev.i2 = loc;
    ev.i3 = down ? 1 : 0;
    ev.flags = is_repeat ? 1u : 0u;
    ev.timestamp_ms = time_ms;
    ev.reserved = (!typed_cps.empty()) ? static_cast<uint64_t>(typed_cps[0]) : 0ull;
    wl_emit_event(win, ev);

    for (uint32_t cp : typed_cps) {
        DcompEvent cev{};
        cev.type = DCOMP_EVENT_CHAR;
        cev.modifiers = win->modifiers;
        cev.i2 = static_cast<int32_t>(cp);
        cev.timestamp_ms = time_ms;
        wl_emit_event(win, cev);
    }
}

static void keyboard_key(void* data, wl_keyboard*, uint32_t serial, uint32_t time_ms, uint32_t key, uint32_t state) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->last_input_serial = serial;
    const bool down = (state == WL_KEYBOARD_KEY_STATE_PRESSED);
    emit_xkb_key(win, key, down, false, time_ms);

    if (down && win->xkb_km && win->repeat_rate > 0 && xkb_keymap_key_repeats(win->xkb_km, key + 8u)) {
        win->repeat_key = key;
        win->next_repeat_ms = wl_now_ms() + static_cast<uint64_t>(std::max<int32_t>(50, win->repeat_delay_ms));
    } else if (!down && win->repeat_key == key) {
        win->repeat_key = 0;
        win->next_repeat_ms = 0;
    }
}

static void keyboard_modifiers(void* data, wl_keyboard*, uint32_t serial, uint32_t depressed, uint32_t latched, uint32_t locked, uint32_t group) {
    (void)serial;
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || !win->xkb_st) return;
    xkb_state_update_mask(win->xkb_st, depressed, latched, locked, 0, 0, group);
    win->modifiers = wl_query_xkb_modifiers(win->xkb_st);
}

static void keyboard_repeat_info(void* data, wl_keyboard*, int32_t rate, int32_t delay) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->repeat_rate = rate;
    win->repeat_delay_ms = delay;
}

static const wl_keyboard_listener kKeyboardListener = {
    .keymap = keyboard_keymap,
    .enter = keyboard_enter,
    .leave = keyboard_leave,
    .key = keyboard_key,
    .modifiers = keyboard_modifiers,
    .repeat_info = keyboard_repeat_info,
};

// ---- wl_touch listener ----

static void touch_down(void* data, wl_touch*, uint32_t serial, uint32_t time_ms, wl_surface* surface, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || surface != win->surface) return;
    win->last_input_serial = serial;
    win->active_touch_serials[id] = serial;
    win->active_gesture_serial = serial;
    win->active_gesture_is_touch = true;
    win->active_gesture_id = id;
    const float px = static_cast<float>(wl_fixed_to_double(x)) * win->dpi_scale;
    const float py = static_cast<float>(wl_fixed_to_double(y)) * win->dpi_scale;
    win->active_touches[id] = {px, py};

    DcompEvent ev{};
    ev.type = DCOMP_EVENT_POINTER_TOUCH;
    ev.modifiers = win->modifiers;
    ev.i0 = id;
    ev.i1 = 1; // down
    ev.f0 = px;
    ev.f1 = py;
    ev.f2 = 1.0f;
    ev.timestamp_ms = time_ms;
    wl_emit_event(win, ev);
}

static void touch_up(void* data, wl_touch*, uint32_t serial, uint32_t time_ms, int32_t id) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->last_input_serial = serial;
    float px = 0.0f, py = 0.0f;
    auto it = win->active_touches.find(id);
    if (it != win->active_touches.end()) {
        px = it->second.first;
        py = it->second.second;
        win->active_touches.erase(it);
    }
    win->active_touch_serials.erase(id);
    if (win->active_gesture_is_touch && win->active_gesture_id == id) {
        win->active_gesture_serial = 0;
    }

    DcompEvent ev{};
    ev.type = DCOMP_EVENT_POINTER_TOUCH;
    ev.modifiers = win->modifiers;
    ev.i0 = id;
    ev.i1 = 3; // up
    ev.f0 = px;
    ev.f1 = py;
    ev.f2 = 0.0f;
    ev.timestamp_ms = time_ms;
    wl_emit_event(win, ev);
}

static void touch_motion(void* data, wl_touch*, uint32_t time_ms, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    const float px = static_cast<float>(wl_fixed_to_double(x)) * win->dpi_scale;
    const float py = static_cast<float>(wl_fixed_to_double(y)) * win->dpi_scale;
    win->active_touches[id] = {px, py};

    DcompEvent ev{};
    ev.type = DCOMP_EVENT_POINTER_TOUCH;
    ev.modifiers = win->modifiers;
    ev.i0 = id;
    ev.i1 = 2; // move
    ev.f0 = px;
    ev.f1 = py;
    ev.f2 = 1.0f;
    ev.timestamp_ms = time_ms;
    wl_emit_event(win, ev);
}

static void touch_frame(void*, wl_touch*) {}

static void touch_cancel(void* data, wl_touch*) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->active_touches.clear();
    win->active_touch_serials.clear();
    if (win->active_gesture_is_touch) {
        win->active_gesture_serial = 0;
    }
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_POINTER_CANCEL;
    ev.flags = 1u; // touch
    wl_emit_event(win, ev);
}

static void touch_shape(void*, wl_touch*, int32_t, wl_fixed_t, wl_fixed_t) {}
static void touch_orientation(void*, wl_touch*, int32_t, wl_fixed_t) {}

static const wl_touch_listener kTouchListener = {
    .down = touch_down,
    .up = touch_up,
    .motion = touch_motion,
    .frame = touch_frame,
    .cancel = touch_cancel,
    .shape = touch_shape,
    .orientation = touch_orientation,
};

// ---- wl_seat listener ----

static void seat_capabilities(void* data, wl_seat* seat, uint32_t caps) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;

    const bool has_ptr = (caps & WL_SEAT_CAPABILITY_POINTER) != 0;
    if (has_ptr && !win->pointer) {
        win->pointer = wl_seat_get_pointer(seat);
        wl_pointer_add_listener(win->pointer, &kPointerListener, win);
        if (win->cursor_shape_mgr && !win->cursor_shape_dev) {
            win->cursor_shape_dev = wp_cursor_shape_manager_v1_get_pointer(win->cursor_shape_mgr, win->pointer);
        }
    } else if (!has_ptr && win->pointer) {
        if (win->cursor_shape_dev) { wp_cursor_shape_device_v1_destroy(win->cursor_shape_dev); win->cursor_shape_dev = nullptr; }
        wl_pointer_destroy(win->pointer);
        win->pointer = nullptr;
    }

    const bool has_kbd = (caps & WL_SEAT_CAPABILITY_KEYBOARD) != 0;
    if (has_kbd && !win->keyboard) {
        win->keyboard = wl_seat_get_keyboard(seat);
        wl_keyboard_add_listener(win->keyboard, &kKeyboardListener, win);
    } else if (!has_kbd && win->keyboard) {
        wl_keyboard_destroy(win->keyboard);
        win->keyboard = nullptr;
    }

    const bool has_touch = (caps & WL_SEAT_CAPABILITY_TOUCH) != 0;
    if (has_touch && !win->touch) {
        win->touch = wl_seat_get_touch(seat);
        wl_touch_add_listener(win->touch, &kTouchListener, win);
    } else if (!has_touch && win->touch) {
        wl_touch_destroy(win->touch);
        win->touch = nullptr;
    }
}

static void seat_name(void*, wl_seat*, const char*) {}

static const wl_seat_listener kSeatListener = {
    .capabilities = seat_capabilities,
    .name = seat_name,
};

// ---- wl_data_device / wl_data_offer / wl_data_source (Wayland Clipboard) ----

static void data_offer_offer(void* data, wl_data_offer* offer, const char* mime_type) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || !offer || !mime_type) return;
    auto it = win->pending_offers.find(offer);
    if (it == win->pending_offers.end()) return;
    WlOfferFormats& fmt = it->second;
    if (std::strcmp(mime_type, "text/plain;charset=utf-8") == 0) {
        fmt.has_utf8 = true;
        fmt.preferred_mime = "text/plain;charset=utf-8";
    } else if (std::strcmp(mime_type, "UTF8_STRING") == 0 && !fmt.has_utf8) {
        fmt.has_utf8 = true;
        fmt.preferred_mime = "UTF8_STRING";
    } else if (std::strcmp(mime_type, "text/plain") == 0 && !fmt.has_utf8) {
        fmt.has_plain = true;
        if (fmt.preferred_mime.empty()) fmt.preferred_mime = "text/plain";
    }
    // If compositor adds a format after selection() already bound this offer, sync live state too
    if (win->current_selection_offer == offer) {
        win->offer_has_utf8 = fmt.has_utf8;
        win->offer_has_plain = fmt.has_plain;
        win->offer_preferred_mime = fmt.preferred_mime;
    }
}

static void data_offer_source_actions(void*, wl_data_offer*, uint32_t) {}
static void data_offer_action(void*, wl_data_offer*, uint32_t) {}

static const wl_data_offer_listener kDataOfferListener = {
    .offer = data_offer_offer,
    .source_actions = data_offer_source_actions,
    .action = data_offer_action,
};

static void data_device_data_offer(void* data, wl_data_device*, wl_data_offer* id) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || !id) return;
    win->pending_offers[id] = WlOfferFormats{};
    wl_data_offer_add_listener(id, &kDataOfferListener, win);
}
static void data_device_enter(void* data, wl_data_device*, uint32_t, wl_surface*, wl_fixed_t, wl_fixed_t, wl_data_offer* id) {
    auto* win = static_cast<DcompWindow*>(data);
    if (id) {
        if (win) win->pending_offers.erase(id);
        wl_data_offer_destroy(id);
    }
}
static void data_device_leave(void*, wl_data_device*) {}
static void data_device_motion(void*, wl_data_device*, uint32_t, wl_fixed_t, wl_fixed_t) {}
static void data_device_drop(void*, wl_data_device*) {}
static void data_device_selection(void* data, wl_data_device*, wl_data_offer* id) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    if (win->current_selection_offer && win->current_selection_offer != id) {
        win->pending_offers.erase(win->current_selection_offer);
        wl_data_offer_destroy(win->current_selection_offer);
    }
    win->current_selection_offer = id;
    win->cached_clip_valid = false;
    win->cached_clip_offer = nullptr;
    win->cached_clip_utf16.clear();

    if (!id) {
        win->offer_has_utf8 = false;
        win->offer_has_plain = false;
        win->offer_preferred_mime.clear();
        return;
    }
    auto it = win->pending_offers.find(id);
    if (it != win->pending_offers.end()) {
        win->offer_has_utf8 = it->second.has_utf8;
        win->offer_has_plain = it->second.has_plain;
        win->offer_preferred_mime = it->second.preferred_mime;
    } else {
        win->offer_has_utf8 = false;
        win->offer_has_plain = false;
        win->offer_preferred_mime.clear();
    }
}

static const wl_data_device_listener kDataDeviceListener = {
    .data_offer = data_device_data_offer,
    .enter = data_device_enter,
    .leave = data_device_leave,
    .motion = data_device_motion,
    .drop = data_device_drop,
    .selection = data_device_selection,
};

static void data_source_target(void*, wl_data_source*, const char*) {}
static void data_source_send(void* data, wl_data_source*, const char* mime_type, int32_t fd) {
    (void)mime_type;
    auto* win = static_cast<DcompWindow*>(data);
    if (win && fd >= 0 && !win->owned_clipboard_utf8.empty()) {
        // Non-blocking bounded write so a slow or hung clipboard receiver can never freeze the UI thread
        const int fl = fcntl(fd, F_GETFL, 0);
        if (fl >= 0) fcntl(fd, F_SETFL, fl | O_NONBLOCK);
        const char* p = win->owned_clipboard_utf8.data();
        size_t rem = win->owned_clipboard_utf8.size();
        const uint64_t deadline = wl_now_ms() + 250ull;
        while (rem > 0) {
            ssize_t w = write(fd, p, rem);
            if (w > 0) {
                p += w;
                rem -= static_cast<size_t>(w);
            } else if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                const uint64_t now = wl_now_ms();
                if (now >= deadline) break;
                struct pollfd pfd{};
                pfd.fd = fd;
                pfd.events = POLLOUT;
                if (poll(&pfd, 1, static_cast<int>(deadline - now)) <= 0) break;
            } else if (w < 0 && errno == EINTR) {
                continue;
            } else {
                break;
            }
        }
    }
    if (fd >= 0) close(fd);
}
static void data_source_cancelled(void* data, wl_data_source* src) {
    auto* win = static_cast<DcompWindow*>(data);
    if (win && win->owned_selection_source == src) {
        win->owned_selection_source = nullptr;
    }
    wl_data_source_destroy(src);
}
static void data_source_dnd_drop_performed(void*, wl_data_source*) {}
static void data_source_dnd_finished(void*, wl_data_source*) {}
static void data_source_action(void*, wl_data_source*, uint32_t) {}

static const wl_data_source_listener kDataSourceListener = {
    .target = data_source_target,
    .send = data_source_send,
    .cancelled = data_source_cancelled,
    .dnd_drop_performed = data_source_dnd_drop_performed,
    .dnd_finished = data_source_dnd_finished,
    .action = data_source_action,
};

// ---- zwp_text_input_v3 (Wayland CJK / IME) ----

static void wl_emit_ime(
    DcompWindow* win,
    int32_t event_type,
    const uint16_t* text_utf16,
    uint32_t text_len,
    int32_t cursor_start,
    int32_t cursor_end
) {
    if (!win || win->closing || !win->on_ime) return;
    win->on_ime(win->ime_user_data, event_type, text_utf16, text_len, cursor_start, cursor_end);
}

static void wl_ime_clear_pending(DcompWindow* win) {
    if (!win) return;
    win->pending_preedit_set = false;
    win->pending_preedit_utf8.clear();
    win->pending_preedit_cursor_begin = -1;
    win->pending_preedit_cursor_end = -1;
    win->pending_commit_set = false;
    win->pending_commit_utf8.clear();
    win->pending_delete_set = false;
    win->pending_delete_before_bytes = 0;
    win->pending_delete_after_bytes = 0;
}

static void wl_ime_map_content_type(int32_t purpose, uint32_t& out_hint, uint32_t& out_purpose) {
    out_hint = ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE;
    switch (purpose) {
        case DCOMP_IME_PURPOSE_PASSWORD:
            out_hint = ZWP_TEXT_INPUT_V3_CONTENT_HINT_SENSITIVE_DATA;
            out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PASSWORD;
            break;
        case DCOMP_IME_PURPOSE_NUMBER:
            out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NUMBER;
            break;
        case DCOMP_IME_PURPOSE_EMAIL:
            out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_EMAIL;
            break;
        case DCOMP_IME_PURPOSE_URL:
            out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_URL;
            break;
        case DCOMP_IME_PURPOSE_PHONE:
            out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PHONE;
            break;
        case DCOMP_IME_PURPOSE_NORMAL:
        default:
            out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NORMAL;
            break;
    }
}

static void wl_ime_push_state(DcompWindow* win, bool send_enable) {
    if (!win || !win->text_input || !win->ime_surface_entered || !win->ime_enabled) return;
    if (send_enable) {
        zwp_text_input_v3_enable(win->text_input);
    }
    uint32_t hint = ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE;
    uint32_t purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NORMAL;
    wl_ime_map_content_type(win->ime_purpose, hint, purpose);
    zwp_text_input_v3_set_content_type(win->text_input, hint, purpose);

    if (win->has_ime_cursor_rect) {
        const float s = (win->dpi_scale > 0.0f) ? win->dpi_scale : 1.0f;
        const int32_t lx = static_cast<int32_t>(std::lround(win->ime_cursor_x_px / s));
        const int32_t ly = static_cast<int32_t>(std::lround(win->ime_cursor_y_px / s));
        const int32_t lw = std::max<int32_t>(1, static_cast<int32_t>(std::lround(win->ime_cursor_w_px / s)));
        const int32_t lh = std::max<int32_t>(1, static_cast<int32_t>(std::lround(win->ime_cursor_h_px / s)));
        zwp_text_input_v3_set_cursor_rectangle(win->text_input, lx, ly, lw, lh);
    }
    if (win->has_ime_surrounding) {
        zwp_text_input_v3_set_surrounding_text(
            win->text_input,
            win->ime_surrounding_utf8.c_str(),
            win->ime_surrounding_cursor_byte,
            win->ime_surrounding_anchor_byte
        );
        zwp_text_input_v3_set_text_change_cause(win->text_input, ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER);
    }
    zwp_text_input_v3_commit(win->text_input);
    if (win->display) wl_display_flush(win->display);
}

static void text_input_enter(void* data, zwp_text_input_v3*, wl_surface* surface) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || surface != win->surface) return;
    win->ime_surface_entered = true;
    wl_ime_clear_pending(win);
    if (win->ime_enabled) {
        wl_ime_push_state(win, /*send_enable=*/true);
    }
}

static void text_input_leave(void* data, zwp_text_input_v3*, wl_surface* surface) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || surface != win->surface) return;
    win->ime_surface_entered = false;
    wl_ime_clear_pending(win);
    if (win->ime_composing) {
        win->ime_composing = false;
        wl_emit_ime(win, DCOMP_IME_EVENT_END, nullptr, 0, -1, -1);
    }
}

static void text_input_preedit_string(
    void* data,
    zwp_text_input_v3*,
    const char* text,
    int32_t cursor_begin,
    int32_t cursor_end
) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->pending_preedit_set = true;
    win->pending_preedit_utf8 = text ? text : "";
    win->pending_preedit_cursor_begin = cursor_begin;
    win->pending_preedit_cursor_end = cursor_end;
}

static void text_input_commit_string(void* data, zwp_text_input_v3*, const char* text) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->pending_commit_set = true;
    win->pending_commit_utf8 = text ? text : "";
}

static void text_input_delete_surrounding_text(
    void* data,
    zwp_text_input_v3*,
    uint32_t before_length,
    uint32_t after_length
) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->pending_delete_set = true;
    win->pending_delete_before_bytes = before_length;
    win->pending_delete_after_bytes = after_length;
}

static void text_input_done(void* data, zwp_text_input_v3*, uint32_t serial) {
    (void)serial;
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || !win->ime_surface_entered) {
        wl_ime_clear_pending(win);
        return;
    }

    // Snapshot & clear pending double-buffered state before invoking re-entrant callbacks.
    const bool has_delete = win->pending_delete_set;
    const uint32_t del_before_bytes = win->pending_delete_before_bytes;
    const uint32_t del_after_bytes = win->pending_delete_after_bytes;
    const bool has_commit = win->pending_commit_set;
    std::string commit_utf8 = std::move(win->pending_commit_utf8);
    const bool has_preedit = win->pending_preedit_set;
    std::string preedit_utf8 = std::move(win->pending_preedit_utf8);
    const int32_t preedit_cbegin = win->pending_preedit_cursor_begin;
    const int32_t preedit_cend = win->pending_preedit_cursor_end;
    wl_ime_clear_pending(win);

    // Apply in strict zwp_text_input_v3 spec order:
    // 1. Delete surrounding text (clearing active preedit first if any)
    // 2. Commit string (replaces active preedit or inserts at caret)
    // 3. New preedit string (or end composition if omitted/empty)
    if (has_delete && (del_before_bytes > 0 || del_after_bytes > 0)) {
        if (win->ime_composing) {
            win->ime_composing = false;
            wl_emit_ime(win, DCOMP_IME_EVENT_END, nullptr, 0, -1, -1);
        }
        const size_t cur_b = std::min<size_t>(
            static_cast<size_t>(std::max<int32_t>(0, win->ime_surrounding_cursor_byte)),
            win->ime_surrounding_utf8.size()
        );
        const size_t start_b = (del_before_bytes <= cur_b) ? (cur_b - del_before_bytes) : 0u;
        const size_t end_b = std::min(win->ime_surrounding_utf8.size(), cur_b + del_after_bytes);
        const int32_t before_u16 = wl_utf8_slice_utf16_len(win->ime_surrounding_utf8, start_b, cur_b);
        const int32_t after_u16 = wl_utf8_slice_utf16_len(win->ime_surrounding_utf8, cur_b, end_b);
        if (before_u16 > 0 || after_u16 > 0) {
            wl_emit_ime(win, DCOMP_IME_EVENT_DELETE_SURROUND, nullptr, 0, before_u16, after_u16);
        }
    }

    if (has_commit) {
        std::vector<uint16_t> u16 = utf8_to_utf16(commit_utf8);
        win->ime_composing = false;
        wl_emit_ime(
            win,
            DCOMP_IME_EVENT_COMMIT,
            u16.empty() ? nullptr : u16.data(),
            static_cast<uint32_t>(u16.size()),
            -1,
            -1
        );
    }

    if (has_preedit && !preedit_utf8.empty()) {
        std::vector<uint16_t> u16 = utf8_to_utf16(preedit_utf8);
        const int32_t cstart = wl_utf8_byte_offset_to_utf16(preedit_utf8, preedit_cbegin);
        const int32_t cend = wl_utf8_byte_offset_to_utf16(preedit_utf8, preedit_cend);
        win->ime_composing = true;
        wl_emit_ime(
            win,
            DCOMP_IME_EVENT_PREEDIT,
            u16.empty() ? nullptr : u16.data(),
            static_cast<uint32_t>(u16.size()),
            cstart,
            cend
        );
    } else if (win->ime_composing) {
        win->ime_composing = false;
        wl_emit_ime(win, DCOMP_IME_EVENT_END, nullptr, 0, -1, -1);
    }
}

static const zwp_text_input_v3_listener kTextInputListener = {
    .enter = text_input_enter,
    .leave = text_input_leave,
    .preedit_string = text_input_preedit_string,
    .commit_string = text_input_commit_string,
    .delete_surrounding_text = text_input_delete_surrounding_text,
    .done = text_input_done,
};

static void wl_ime_try_create(DcompWindow* win) {
    if (!win || win->text_input || !win->text_input_mgr || !win->seat) return;
    win->text_input = zwp_text_input_manager_v3_get_text_input(win->text_input_mgr, win->seat);
    if (win->text_input) {
        zwp_text_input_v3_add_listener(win->text_input, &kTextInputListener, win);
    }
}

// ---- wl_registry listener ----

static void registry_global(void* data, wl_registry* reg, uint32_t name, const char* iface, uint32_t ver) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || !iface) return;

    if (std::strcmp(iface, wl_compositor_interface.name) == 0) {
        win->compositor = static_cast<wl_compositor*>(
            wl_registry_bind(reg, name, &wl_compositor_interface, std::min<uint32_t>(ver, 6u))
        );
    } else if (std::strcmp(iface, wl_subcompositor_interface.name) == 0) {
        win->subcompositor = static_cast<wl_subcompositor*>(
            wl_registry_bind(reg, name, &wl_subcompositor_interface, 1u)
        );
    } else if (std::strcmp(iface, wl_shm_interface.name) == 0) {
        win->shm = static_cast<wl_shm*>(wl_registry_bind(reg, name, &wl_shm_interface, 1u));
    } else if (std::strcmp(iface, wl_seat_interface.name) == 0 && !win->seat) {
        win->seat = static_cast<wl_seat*>(
            wl_registry_bind(reg, name, &wl_seat_interface, std::min<uint32_t>(ver, 8u))
        );
        wl_seat_add_listener(win->seat, &kSeatListener, win);
        wl_ime_try_create(win);
    } else if (std::strcmp(iface, wl_data_device_manager_interface.name) == 0) {
        win->data_device_manager = static_cast<wl_data_device_manager*>(
            wl_registry_bind(reg, name, &wl_data_device_manager_interface, std::min<uint32_t>(ver, 3u))
        );
    } else if (std::strcmp(iface, xdg_wm_base_interface.name) == 0) {
        win->xdg_wm_base_obj = static_cast<xdg_wm_base*>(
            wl_registry_bind(reg, name, &xdg_wm_base_interface, std::min<uint32_t>(ver, 5u))
        );
        xdg_wm_base_add_listener(win->xdg_wm_base_obj, &kXdgWmBaseListener, win);
    } else if (std::strcmp(iface, wp_viewporter_interface.name) == 0) {
        win->viewporter = static_cast<wp_viewporter*>(
            wl_registry_bind(reg, name, &wp_viewporter_interface, 1u)
        );
    } else if (std::strcmp(iface, wp_fractional_scale_manager_v1_interface.name) == 0) {
        win->fractional_scale_mgr = static_cast<wp_fractional_scale_manager_v1*>(
            wl_registry_bind(reg, name, &wp_fractional_scale_manager_v1_interface, 1u)
        );
    } else if (std::strcmp(iface, wp_cursor_shape_manager_v1_interface.name) == 0) {
        win->cursor_shape_mgr = static_cast<wp_cursor_shape_manager_v1*>(
            wl_registry_bind(reg, name, &wp_cursor_shape_manager_v1_interface, 1u)
        );
    } else if (std::strcmp(iface, zxdg_decoration_manager_v1_interface.name) == 0) {
        win->decoration_mgr = static_cast<zxdg_decoration_manager_v1*>(
            wl_registry_bind(reg, name, &zxdg_decoration_manager_v1_interface, 1u)
        );
    } else if (std::strcmp(iface, xdg_activation_v1_interface.name) == 0) {
        win->activation_mgr = static_cast<xdg_activation_v1*>(
            wl_registry_bind(reg, name, &xdg_activation_v1_interface, 1u)
        );
    } else if (std::strcmp(iface, zwp_text_input_manager_v3_interface.name) == 0 && !win->text_input_mgr) {
        win->text_input_mgr = static_cast<zwp_text_input_manager_v3*>(
            wl_registry_bind(reg, name, &zwp_text_input_manager_v3_interface, 1u)
        );
        wl_ime_try_create(win);
#if DCOMP_HAS_XDG_TOPLEVEL_ICON
    } else if (std::strcmp(iface, xdg_toplevel_icon_manager_v1_interface.name) == 0) {
        win->icon_mgr = static_cast<xdg_toplevel_icon_manager_v1*>(
            wl_registry_bind(reg, name, &xdg_toplevel_icon_manager_v1_interface, 1u)
        );
#endif
    } else if (std::strcmp(iface, wl_output_interface.name) == 0) {
        wl_output* out = static_cast<wl_output*>(
            wl_registry_bind(reg, name, &wl_output_interface, std::min<uint32_t>(ver, 4u))
        );
        if (out) {
            win->outputs.push_back(WlOutputInfo{name, out, 1});
            wl_output_add_listener(out, &kOutputListener, win);
        }
    }
}

static void registry_global_remove(void* data, wl_registry*, uint32_t name) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    for (auto it = win->outputs.begin(); it != win->outputs.end(); ++it) {
        if (it->name == name) {
            win->entered_outputs.erase(
                std::remove(win->entered_outputs.begin(), win->entered_outputs.end(), it->output),
                win->entered_outputs.end()
            );
            if (it->output) wl_output_destroy(it->output);
            win->outputs.erase(it);
            break;
        }
    }
}

static const wl_registry_listener kRegistryListener = {
    .global = registry_global,
    .global_remove = registry_global_remove,
};

static void wl_apply_toplevel_properties(DcompWindow* win) {
    if (!win || !win->toplevel) return;
    xdg_toplevel_set_title(win->toplevel, win->title_utf8.c_str());
    xdg_toplevel_set_app_id(win->toplevel, win->app_id_utf8.c_str());

    const float s = (win->dpi_scale > 0.0f) ? win->dpi_scale : 1.0f;
    if (!win->resizable) {
        xdg_toplevel_set_min_size(win->toplevel, static_cast<int32_t>(win->logical_width), static_cast<int32_t>(win->logical_height));
        xdg_toplevel_set_max_size(win->toplevel, static_cast<int32_t>(win->logical_width), static_cast<int32_t>(win->logical_height));
    } else {
        if (win->min_width_px > 0 || win->min_height_px > 0) {
            xdg_toplevel_set_min_size(
                win->toplevel,
                static_cast<int32_t>(std::lround(win->min_width_px / s)),
                static_cast<int32_t>(std::lround(win->min_height_px / s))
            );
        }
        if (win->max_width_px > 0 || win->max_height_px > 0) {
            xdg_toplevel_set_max_size(
                win->toplevel,
                static_cast<int32_t>(std::lround(win->max_width_px / s)),
                static_cast<int32_t>(std::lround(win->max_height_px / s))
            );
        }
    }

    if (win->decoration) {
        zxdg_toplevel_decoration_v1_set_mode(
            win->decoration,
            win->decorated
                ? ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE
                : ZXDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE
        );
    }

#if DCOMP_HAS_XDG_TOPLEVEL_ICON
    if (win->icon_mgr && win->current_icon) {
        xdg_toplevel_icon_manager_v1_set_icon(win->icon_mgr, win->toplevel, win->current_icon);
    }
#endif

    if (win->requested_fullscreen) {
        xdg_toplevel_set_fullscreen(win->toplevel, nullptr);
    } else if (win->requested_maximized) {
        xdg_toplevel_set_maximized(win->toplevel);
    }
}

// ---- Window Create & Destroy ----

DCOMP_API DcompResult dcomp_window_create(const DcompWindowConfig* cfg, DcompWindow** out_win) {
    if (!cfg || !out_win || cfg->struct_size < sizeof(DcompWindowConfig)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_win = nullptr;

    if (!g_wl_state.initialized.load(std::memory_order_acquire)) {
        DcompResult ir = dcomp_global_init(
            DCOMP_HOST_ABI_VERSION,
            (cfg->debug_layer ? DCOMP_INIT_FLAG_DEBUG_LAYER : 0u) |
            (cfg->prefer_warp ? DCOMP_INIT_FLAG_PREFER_WARP : 0u)
        );
        if (ir != DCOMP_OK) return ir;
    }

    auto* win = new (std::nothrow) DcompWindow();
    if (!win) return DCOMP_ERR_OUT_OF_MEMORY;

    win->resizable = (cfg->resizable != 0);
    win->decorated = (cfg->decorated != 0);
    win->debug_layer = (cfg->debug_layer != 0);
    win->prefer_software = (cfg->prefer_warp != 0) || g_wl_state.prefer_software.load(std::memory_order_relaxed);
    win->logical_width = std::max<uint32_t>(1u, cfg->width_dp);
    win->logical_height = std::max<uint32_t>(1u, cfg->height_dp);
    if (cfg->initial_placement) {
        if (cfg->initial_placement->struct_size < sizeof(DcompWindowPlacement) ||
            cfg->initial_placement->width <= 0 ||
            cfg->initial_placement->height <= 0) {
            delete win;
            return DCOMP_ERR_INVALID_ARG;
        }
        win->logical_width = static_cast<uint32_t>(cfg->initial_placement->width);
        win->logical_height = static_cast<uint32_t>(cfg->initial_placement->height);
        win->requested_maximized = (cfg->initial_placement->mode == DCOMP_PLACEMENT_MAXIMIZED);
        win->requested_fullscreen = (cfg->initial_placement->mode == DCOMP_PLACEMENT_FULLSCREEN);
    }
    win->saved_normal_logical_w = win->logical_width;
    win->saved_normal_logical_h = win->logical_height;
    win->width_px = win->logical_width;
    win->height_px = win->logical_height;
    win->dpi_scale = 1.0f;
    win->title_utf8 = cfg->title_utf16 ? utf16_to_utf8(cfg->title_utf16) : "Compose Wayland";

    // Consume XDG_ACTIVATION_TOKEN once (never treat DESKTOP_STARTUP_ID as an XDG activation token;
    // unsetenv prevents child processes from inheriting a stale token).
    if (const char* env_tok = std::getenv("XDG_ACTIVATION_TOKEN"); env_tok && *env_tok) {
        win->pending_activation_token = env_tok;
        unsetenv("XDG_ACTIVATION_TOKEN");
    }

    win->wake_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (win->wake_fd < 0) {
        delete win;
        return DCOMP_ERR_WIN32;
    }

    win->display = wl_display_connect(nullptr);
    if (!win->display) {
        std::fprintf(stderr, "[dcomp_host][wl] wl_display_connect failed (is WAYLAND_DISPLAY set?)\n");
        close(win->wake_fd);
        delete win;
        return DCOMP_ERR_WIN32;
    }

    win->registry = wl_display_get_registry(win->display);
    wl_registry_add_listener(win->registry, &kRegistryListener, win);
    wl_display_roundtrip(win->display);
    // Second roundtrip to receive wl_seat capabilities, output scales, and xdg_wm_base events
    wl_display_roundtrip(win->display);

    if (!win->compositor || !win->xdg_wm_base_obj) {
        std::fprintf(stderr, "[dcomp_host][wl] Missing mandatory Wayland globals (wl_compositor or xdg_wm_base)\n");
        dcomp_window_destroy(win);
        return DCOMP_ERR_WIN32;
    }

    if (win->data_device_manager && win->seat) {
        win->data_device = wl_data_device_manager_get_data_device(win->data_device_manager, win->seat);
        if (win->data_device) {
            wl_data_device_add_listener(win->data_device, &kDataDeviceListener, win);
        }
    }

    if (win->pointer && win->cursor_shape_mgr && !win->cursor_shape_dev) {
        win->cursor_shape_dev = wp_cursor_shape_manager_v1_get_pointer(win->cursor_shape_mgr, win->pointer);
    }

    win->surface = wl_compositor_create_surface(win->compositor);
    if (!win->surface) {
        dcomp_window_destroy(win);
        return DCOMP_ERR_WIN32;
    }
    wl_surface_add_listener(win->surface, &kSurfaceListener, win);

    if (win->viewporter) {
        win->viewport = wp_viewporter_get_viewport(win->viewporter, win->surface);
    }
    if (win->fractional_scale_mgr) {
        win->fractional_scale = wp_fractional_scale_manager_v1_get_fractional_scale(
            win->fractional_scale_mgr, win->surface
        );
        if (win->fractional_scale) {
            wp_fractional_scale_v1_add_listener(win->fractional_scale, &kFractionalScaleListener, win);
        }
    }

    win->xdg_surf = xdg_wm_base_get_xdg_surface(win->xdg_wm_base_obj, win->surface);
    xdg_surface_add_listener(win->xdg_surf, &kXdgSurfaceListener, win);

    win->toplevel = xdg_surface_get_toplevel(win->xdg_surf);
    xdg_toplevel_add_listener(win->toplevel, &kXdgToplevelListener, win);

    if (!win->decorated) {
        win->decoration_mode = DCOMP_DECORATION_NONE;
    } else if (win->decoration_mgr) {
        win->decoration_mode = DCOMP_DECORATION_SERVER_SIDE;
    } else {
        // Compositor does not expose zxdg_decoration_manager_v1 (e.g. GNOME/Mutter): use client-side frame
        win->decoration_mode = DCOMP_DECORATION_CLIENT_SIDE;
    }

    if (win->decoration_mgr) {
        win->decoration = zxdg_decoration_manager_v1_get_toplevel_decoration(win->decoration_mgr, win->toplevel);
        if (win->decoration) {
            zxdg_toplevel_decoration_v1_add_listener(win->decoration, &kDecorationListener, win);
        }
    }

    wl_apply_toplevel_properties(win);

    // Initial role commit (empty buffer -> window stays invisible/flash-free) and wait on the real
    // Wayland display socket with a single failure deadline so a broken compositor never hangs startup.
    wl_surface_commit(win->surface);
    const uint64_t configure_deadline_ms = wl_now_ms() + 10000ull;
    const int wl_fd = wl_display_get_fd(win->display);
    while (!win->configured) {
        while (wl_display_prepare_read(win->display) != 0) {
            if (wl_display_dispatch_pending(win->display) < 0) {
                dcomp_window_destroy(win);
                return DCOMP_ERR_WIN32;
            }
            if (win->configured) break;
        }
        if (win->configured) break;

        bool need_pollout = false;
        if (wl_display_flush(win->display) < 0) {
            if (errno == EAGAIN) {
                need_pollout = true;
            } else {
                wl_display_cancel_read(win->display);
                dcomp_window_destroy(win);
                return DCOMP_ERR_WIN32;
            }
        }

        struct pollfd pfd{};
        pfd.fd = wl_fd;
        pfd.events = static_cast<short>(POLLIN | (need_pollout ? POLLOUT : 0));
        int prc = 0;
        while (true) {
            const uint64_t now_ms = wl_now_ms();
            if (now_ms >= configure_deadline_ms) {
                prc = 0;
                break;
            }
            const int rem_ms = static_cast<int>(std::min<uint64_t>(configure_deadline_ms - now_ms, 60000ull));
            prc = poll(&pfd, 1, rem_ms);
            if (prc < 0 && errno == EINTR) continue;
            break;
        }

        if (prc <= 0 || (pfd.revents & (POLLERR | POLLHUP | POLLNVAL))) {
            wl_display_cancel_read(win->display);
            if (prc == 0) {
                std::fprintf(stderr, "[dcomp_host][wl] Timed out waiting for initial xdg_surface.configure\n");
            }
            dcomp_window_destroy(win);
            return DCOMP_ERR_WIN32;
        }

        if (pfd.revents & POLLIN) {
            if (wl_display_read_events(win->display) < 0 || wl_display_dispatch_pending(win->display) < 0) {
                dcomp_window_destroy(win);
                return DCOMP_ERR_WIN32;
            }
        } else {
            wl_display_cancel_read(win->display);
        }
    }

    // Reconcile initial_placement pixel dimensions & saved normal geometry
    if (cfg->initial_placement &&
        cfg->initial_placement->struct_size >= sizeof(DcompWindowPlacement) &&
        cfg->initial_placement->width > 0 &&
        cfg->initial_placement->height > 0) {
        const uint32_t req_norm_lw = std::max<uint32_t>(
            1u, static_cast<uint32_t>(std::lround(cfg->initial_placement->width / win->dpi_scale))
        );
        const uint32_t req_norm_lh = std::max<uint32_t>(
            1u, static_cast<uint32_t>(std::lround(cfg->initial_placement->height / win->dpi_scale))
        );
        win->saved_normal_logical_w = req_norm_lw;
        win->saved_normal_logical_h = req_norm_lh;
        if (win->pending_w == 0 && win->pending_h == 0 && !win->maximized && !win->fullscreen) {
            win->width_px = static_cast<uint32_t>(cfg->initial_placement->width);
            win->height_px = static_cast<uint32_t>(cfg->initial_placement->height);
            win->logical_width = req_norm_lw;
            win->logical_height = req_norm_lh;
        } else {
            win->width_px = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(win->logical_width * win->dpi_scale)));
            win->height_px = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(win->logical_height * win->dpi_scale)));
        }
    } else {
        win->width_px = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(win->logical_width * win->dpi_scale)));
        win->height_px = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(win->logical_height * win->dpi_scale)));
        if (!win->maximized && !win->fullscreen) {
            win->saved_normal_logical_w = win->logical_width;
            win->saved_normal_logical_h = win->logical_height;
        }
    }
    win->last_notified_width_px = win->width_px;
    win->last_notified_height_px = win->height_px;
    win->last_notified_dpi_scale = win->dpi_scale;
    xdg_surface_set_window_geometry(
        win->xdg_surf, 0, 0,
        static_cast<int32_t>(win->logical_width),
        static_cast<int32_t>(win->logical_height)
    );

    DcompResult egl_res = wl_egl_init(win);
    if (egl_res != DCOMP_OK) {
        dcomp_window_destroy(win);
        return egl_res;
    }

    wl_portal_init(win);

    win->visible = (cfg->visible != 0);
    g_wl_state.live_windows.fetch_add(1, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(g_wl_state.mutex);
        g_wl_state.active_windows.push_back(win);
    }

    *out_win = win;
    return DCOMP_OK;
}

DCOMP_API void dcomp_window_destroy(DcompWindow* win) {
    if (!win) return;
    win->closing = true;
    win->on_event = nullptr;
    win->on_sync_resize = nullptr;
    win->on_ime = nullptr;
    win->ime_user_data = nullptr;

    bool was_registered = false;
    {
        std::lock_guard<std::mutex> lock(g_wl_state.mutex);
        auto it = std::find(g_wl_state.active_windows.begin(), g_wl_state.active_windows.end(), win);
        if (it != g_wl_state.active_windows.end()) {
            g_wl_state.active_windows.erase(it);
            was_registered = true;
        }
    }

    wl_portal_destroy(win);
    for (xdg_activation_token_v1* tok : win->pending_activation_tokens) {
        if (tok) xdg_activation_token_v1_destroy(tok);
    }
    win->pending_activation_tokens.clear();

    wl_planes_orphan_all(win);
    wl_egl_destroy(win);

    if (win->owned_selection_source) {
        wl_data_source_destroy(win->owned_selection_source);
        win->owned_selection_source = nullptr;
    }
    for (auto& kv : win->pending_offers) {
        if (kv.first && kv.first != win->current_selection_offer) {
            wl_data_offer_destroy(kv.first);
        }
    }
    win->pending_offers.clear();
    if (win->current_selection_offer) {
        wl_data_offer_destroy(win->current_selection_offer);
        win->current_selection_offer = nullptr;
    }
    if (win->data_device) { wl_data_device_destroy(win->data_device); win->data_device = nullptr; }

#if DCOMP_HAS_XDG_TOPLEVEL_ICON
    if (win->current_icon) { xdg_toplevel_icon_v1_destroy(win->current_icon); win->current_icon = nullptr; }
    wl_shm_destroy_buffer(win->icon_buffer);
    if (win->icon_mgr) { xdg_toplevel_icon_manager_v1_destroy(win->icon_mgr); win->icon_mgr = nullptr; }
#endif

    if (win->decoration) { zxdg_toplevel_decoration_v1_destroy(win->decoration); win->decoration = nullptr; }
    if (win->toplevel) { xdg_toplevel_destroy(win->toplevel); win->toplevel = nullptr; }
    if (win->xdg_surf) { xdg_surface_destroy(win->xdg_surf); win->xdg_surf = nullptr; }
    if (win->fractional_scale) { wp_fractional_scale_v1_destroy(win->fractional_scale); win->fractional_scale = nullptr; }
    if (win->viewport) { wp_viewport_destroy(win->viewport); win->viewport = nullptr; }
    if (win->surface) { wl_surface_destroy(win->surface); win->surface = nullptr; }

    if (win->cursor_surface) { wl_surface_destroy(win->cursor_surface); win->cursor_surface = nullptr; }
    if (win->cursor_theme) { wl_cursor_theme_destroy(win->cursor_theme); win->cursor_theme = nullptr; }
    if (win->cursor_shape_dev) { wp_cursor_shape_device_v1_destroy(win->cursor_shape_dev); win->cursor_shape_dev = nullptr; }
    if (win->pointer) { wl_pointer_destroy(win->pointer); win->pointer = nullptr; }
    if (win->keyboard) { wl_keyboard_destroy(win->keyboard); win->keyboard = nullptr; }
    if (win->touch) { wl_touch_destroy(win->touch); win->touch = nullptr; }

    if (win->xkb_compose_st) { xkb_compose_state_unref(win->xkb_compose_st); win->xkb_compose_st = nullptr; }
    if (win->xkb_compose_tbl) { xkb_compose_table_unref(win->xkb_compose_tbl); win->xkb_compose_tbl = nullptr; }
    if (win->xkb_st) { xkb_state_unref(win->xkb_st); win->xkb_st = nullptr; }
    if (win->xkb_km) { xkb_keymap_unref(win->xkb_km); win->xkb_km = nullptr; }
    if (win->xkb_ctx) { xkb_context_unref(win->xkb_ctx); win->xkb_ctx = nullptr; }

    for (auto& o : win->outputs) {
        if (o.output) wl_output_destroy(o.output);
    }
    win->outputs.clear();
    win->entered_outputs.clear();

    if (win->text_input) { zwp_text_input_v3_destroy(win->text_input); win->text_input = nullptr; }
    if (win->text_input_mgr) { zwp_text_input_manager_v3_destroy(win->text_input_mgr); win->text_input_mgr = nullptr; }
    if (win->activation_mgr) { xdg_activation_v1_destroy(win->activation_mgr); win->activation_mgr = nullptr; }
    if (win->decoration_mgr) { zxdg_decoration_manager_v1_destroy(win->decoration_mgr); win->decoration_mgr = nullptr; }
    if (win->cursor_shape_mgr) { wp_cursor_shape_manager_v1_destroy(win->cursor_shape_mgr); win->cursor_shape_mgr = nullptr; }
    if (win->fractional_scale_mgr) { wp_fractional_scale_manager_v1_destroy(win->fractional_scale_mgr); win->fractional_scale_mgr = nullptr; }
    if (win->viewporter) { wp_viewporter_destroy(win->viewporter); win->viewporter = nullptr; }
    if (win->xdg_wm_base_obj) { xdg_wm_base_destroy(win->xdg_wm_base_obj); win->xdg_wm_base_obj = nullptr; }
    if (win->data_device_manager) { wl_data_device_manager_destroy(win->data_device_manager); win->data_device_manager = nullptr; }
    if (win->seat) { wl_seat_destroy(win->seat); win->seat = nullptr; }
    if (win->shm) { wl_shm_destroy(win->shm); win->shm = nullptr; }
    if (win->subcompositor) { wl_subcompositor_destroy(win->subcompositor); win->subcompositor = nullptr; }
    if (win->compositor) { wl_compositor_destroy(win->compositor); win->compositor = nullptr; }
    if (win->registry) { wl_registry_destroy(win->registry); win->registry = nullptr; }

    if (win->display) {
        wl_display_disconnect(win->display);
        win->display = nullptr;
    }
    if (win->wake_fd >= 0) {
        close(win->wake_fd);
        win->wake_fd = -1;
    }

    if (was_registered) {
        g_wl_state.live_windows.fetch_sub(1, std::memory_order_relaxed);
    }
    delete win;
}

DCOMP_API void dcomp_window_show(DcompWindow* win, int32_t visible) {
    if (!win || !win->surface || !win->display) return;
    const bool want_visible = (visible != 0);
    win->visible = want_visible;
    if (!want_visible) {
        win->awaiting_remap_configure = false;
        win->pending_minimize_after_map = false;
        win->minimized = false;
        win->pending_activation_token.clear();
        for (auto* tok : win->pending_activation_tokens) {
            if (tok) xdg_activation_token_v1_destroy(tok);
        }
        win->pending_activation_tokens.clear();
        if (win->ime_composing) {
            win->ime_composing = false;
            wl_emit_ime(win, DCOMP_IME_EVENT_END, nullptr, 0, -1, -1);
        }
        if (win->text_input && win->ime_surface_entered && win->ime_enabled) {
            zwp_text_input_v3_disable(win->text_input);
            zwp_text_input_v3_commit(win->text_input);
        }
        if (win->mapped) {
            wl_surface_attach(win->surface, nullptr, 0, 0);
            wl_surface_commit(win->surface);
            win->mapped = false;
            win->configured = false;
            win->was_ever_mapped = true;
        }
    } else if (!win->mapped && win->was_ever_mapped) {
        // Per xdg-shell spec, unmapping resets xdg_toplevel role state: re-apply all toplevel
        // properties and issue an empty role commit; presentation waits asynchronously on the
        // real xdg_surface::configure event (checked via dcomp_window_is_configured).
        wl_apply_toplevel_properties(win);
        win->configured = false;
        win->awaiting_remap_configure = true;
        wl_surface_commit(win->surface);
    }
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_callbacks(
    DcompWindow* win,
    DcompEventCallback on_event,
    DcompSyncResizeCallback on_sync_resize,
    void* user_data
) {
    if (!win) return;
    win->on_event = on_event;
    win->on_sync_resize = on_sync_resize;
    win->user_data = user_data;
}

// ---- Event Loop & Cross-Thread Wakeup ----

static void drain_wake_fd(DcompWindow* win) {
    if (!win || win->wake_fd < 0) return;
    uint64_t val = 0;
    while (read(win->wake_fd, &val, sizeof(val)) > 0) {}
    win->wake_pending.store(false, std::memory_order_release);
}

static void pump_key_repeat(DcompWindow* win) {
    if (!win || win->repeat_key == 0 || win->next_repeat_ms == 0 || win->repeat_rate <= 0) return;
    const uint64_t now = wl_now_ms();
    if (now >= win->next_repeat_ms) {
        emit_xkb_key(win, win->repeat_key, true, true, static_cast<uint32_t>(now));
        const uint64_t interval_ms = std::max<uint64_t>(10ull, 1000ull / static_cast<uint64_t>(win->repeat_rate));
        win->next_repeat_ms = now + interval_ms;
    }
}

DCOMP_API DcompResult dcomp_window_poll_events(DcompWindow* win, int32_t* out_quit) {
    if (!win || !win->display) return DCOMP_ERR_INVALID_ARG;
    if (out_quit) *out_quit = 0;

    drain_wake_fd(win);

    wl_display_flush(win->display);
    if (wl_display_prepare_read(win->display) == 0) {
        struct pollfd pfd{};
        pfd.fd = wl_display_get_fd(win->display);
        pfd.events = POLLIN;
        if (poll(&pfd, 1, 0) > 0 && (pfd.revents & POLLIN)) {
            wl_display_read_events(win->display);
        } else {
            wl_display_cancel_read(win->display);
        }
    }
    if (wl_display_dispatch_pending(win->display) < 0) {
        if (out_quit) *out_quit = 1;
        return DCOMP_ERR_WIN32;
    }

    pump_key_repeat(win);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_wait_events(
    DcompWindow* win,
    uint32_t timeout_ms,
    int32_t wait_for_frame_latency,
    int32_t* out_frame_ready
) {
    if (!win || !win->display) return DCOMP_ERR_INVALID_ARG;
    if (out_frame_ready) *out_frame_ready = 0;

    if (wait_for_frame_latency && win->frame_ready.load(std::memory_order_acquire)) {
        if (out_frame_ready) *out_frame_ready = 1;
        return DCOMP_OK;
    }

    int effective_timeout = static_cast<int>(std::min<uint32_t>(timeout_ms, 60000u));
    if (win->repeat_key != 0 && win->next_repeat_ms > 0) {
        const uint64_t now = wl_now_ms();
        const int rem = (win->next_repeat_ms > now) ? static_cast<int>(win->next_repeat_ms - now) : 0;
        effective_timeout = std::min(effective_timeout, rem);
    }

    // Textbook race-free Wayland poll loop
    while (wl_display_prepare_read(win->display) != 0) {
        if (wl_display_dispatch_pending(win->display) < 0) {
            return DCOMP_ERR_WIN32;
        }
        if (wait_for_frame_latency && win->frame_ready.load(std::memory_order_acquire)) {
            if (out_frame_ready) *out_frame_ready = 1;
            return DCOMP_OK;
        }
    }

    wl_display_flush(win->display);

    struct pollfd pfds[3]{};
    pfds[0].fd = wl_display_get_fd(win->display);
    pfds[0].events = POLLIN;
    nfds_t nfds = 1;
    int wake_idx = -1;
    if (win->wake_fd >= 0) {
        wake_idx = static_cast<int>(nfds);
        pfds[nfds].fd = win->wake_fd;
        pfds[nfds].events = POLLIN;
        ++nfds;
    }
    int portal_idx = -1;
    const int portal_fd = wl_portal_get_fd(win);
    if (portal_fd >= 0) {
        portal_idx = static_cast<int>(nfds);
        pfds[nfds].fd = portal_fd;
        pfds[nfds].events = POLLIN;
        ++nfds;
    }

    const int pr = poll(pfds, nfds, effective_timeout);
    if (pr > 0 && (pfds[0].revents & POLLIN)) {
        wl_display_read_events(win->display);
    } else {
        wl_display_cancel_read(win->display);
    }

    if (wake_idx >= 0 && (pfds[wake_idx].revents & POLLIN)) {
        drain_wake_fd(win);
    }
    if (portal_idx >= 0 && pr > 0) {
        const short rev = pfds[portal_idx].revents;
        if (rev & (POLLERR | POLLHUP | POLLNVAL)) {
            wl_portal_retire(win);
        } else if (rev & POLLIN) {
            wl_portal_dispatch(win);
        }
    }

    if (wl_display_dispatch_pending(win->display) < 0) {
        return DCOMP_ERR_WIN32;
    }

    pump_key_repeat(win);
    if (out_frame_ready && wait_for_frame_latency) {
        if (win->frame_ready.load(std::memory_order_acquire)) {
            *out_frame_ready = 1;
        } else if (pr == 0) {
            *out_frame_ready = -1; // Genuine poll timeout (distinguished from input wakeup 0)
        }
    }
    return DCOMP_OK;
}

DCOMP_API void dcomp_window_wake(DcompWindow* win) {
    if (!win || win->closing || win->wake_fd < 0) return;
    if (!win->wake_pending.exchange(true, std::memory_order_acq_rel)) {
        const uint64_t one = 1;
        const ssize_t r = write(win->wake_fd, &one, sizeof(one));
        (void)r;
    }
}

// ---- Window State, Cursors, Placement, Clipboard, URI ----

DCOMP_API void dcomp_window_set_title(DcompWindow* win, const uint16_t* title_utf16) {
    if (!win || !win->toplevel) return;
    win->title_utf8 = title_utf16 ? utf16_to_utf8(title_utf16) : "";
    xdg_toplevel_set_title(win->toplevel, win->title_utf8.c_str());
    if (win->display) wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_app_id(DcompWindow* win, const uint16_t* app_id_utf16) {
    if (!win || !win->toplevel) return;
    std::string id = app_id_utf16 ? utf16_to_utf8(app_id_utf16) : "";
    if (id.empty()) id = "dev.composedcomp";
    win->app_id_utf8 = id;
    xdg_toplevel_set_app_id(win->toplevel, win->app_id_utf8.c_str());
    if (win->display) wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_cursor(DcompWindow* win, int32_t cursor_id) {
    if (!win) return;
    win->cursor_id = cursor_id;
    wl_window_update_cursor(win);
    if (win->display) wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_placement_mode(DcompWindow* win, int32_t mode) {
    if (!win || !win->toplevel) return;
    const bool was_minimized = win->minimized || win->pending_minimize_after_map;
    switch (mode) {
        case DCOMP_PLACEMENT_MINIMIZED:
            // Wayland xdg_toplevel.set_minimized is an advisory request with no compositor ack state;
            // never emit a synthetic DCOMP_EVENT_STATE_CHANGED(MINIMIZED) or gate rendering on it.
            if (win->mapped) {
                win->pending_minimize_after_map = false;
                win->minimized = true;
                xdg_toplevel_set_minimized(win->toplevel);
            } else {
                // Map the first buffer before minimizing so the compositor tracks and can reactivate the toplevel.
                win->pending_minimize_after_map = true;
            }
            break;
        case DCOMP_PLACEMENT_MAXIMIZED:
            win->pending_minimize_after_map = false;
            win->minimized = false;
            win->requested_maximized = true;
            win->requested_fullscreen = false;
            if (win->fullscreen) xdg_toplevel_unset_fullscreen(win->toplevel);
            xdg_toplevel_set_maximized(win->toplevel);
            if (was_minimized && win->maximized && !win->fullscreen) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_STATE_CHANGED;
                ev.i0 = DCOMP_PLACEMENT_MAXIMIZED;
                wl_emit_event(win, ev);
            }
            break;
        case DCOMP_PLACEMENT_FULLSCREEN:
            win->pending_minimize_after_map = false;
            win->minimized = false;
            win->requested_fullscreen = true;
            xdg_toplevel_set_fullscreen(win->toplevel, nullptr);
            if (was_minimized && win->fullscreen) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_STATE_CHANGED;
                ev.i0 = DCOMP_PLACEMENT_FULLSCREEN;
                wl_emit_event(win, ev);
            }
            break;
        case DCOMP_PLACEMENT_NORMAL:
        default:
            win->pending_minimize_after_map = false;
            win->minimized = false;
            win->requested_maximized = false;
            win->requested_fullscreen = false;
            if (win->fullscreen) xdg_toplevel_unset_fullscreen(win->toplevel);
            if (win->maximized) xdg_toplevel_unset_maximized(win->toplevel);
            if (was_minimized && !win->fullscreen && !win->maximized) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_STATE_CHANGED;
                ev.i0 = DCOMP_PLACEMENT_NORMAL;
                wl_emit_event(win, ev);
            }
            break;
    }
    if (win->display) wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_always_on_top(DcompWindow* win, int32_t enabled) {
    // Standard Wayland xdg-shell intentionally leaves always-on-top policy to the compositor.
    (void)win;
    (void)enabled;
}

DCOMP_API void dcomp_window_set_min_max_size(
    DcompWindow* win,
    uint32_t min_w_px,
    uint32_t min_h_px,
    uint32_t max_w_px,
    uint32_t max_h_px
) {
    if (!win || !win->toplevel) return;
    win->min_width_px = min_w_px;
    win->min_height_px = min_h_px;
    win->max_width_px = max_w_px;
    win->max_height_px = max_h_px;
    const float s = (win->dpi_scale > 0.0f) ? win->dpi_scale : 1.0f;
    xdg_toplevel_set_min_size(
        win->toplevel,
        static_cast<int32_t>(std::lround(min_w_px / s)),
        static_cast<int32_t>(std::lround(min_h_px / s))
    );
    xdg_toplevel_set_max_size(
        win->toplevel,
        static_cast<int32_t>(std::lround(max_w_px / s)),
        static_cast<int32_t>(std::lround(max_h_px / s))
    );
    if (win->display) wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_dark_titlebar(DcompWindow* win, int32_t enabled) {
    // Compositor controls SSD theme via XDG desktop portal color-scheme preference.
    (void)win;
    (void)enabled;
}

DCOMP_API DcompResult dcomp_window_set_icon_bgra(
    DcompWindow* win,
    const uint8_t* bgra_pixels,
    uint32_t width,
    uint32_t height
) {
    if (!win || !bgra_pixels || width == 0 || height == 0 ||
        width > kWlMaxIconDimension || height > kWlMaxIconDimension) {
        return DCOMP_ERR_INVALID_ARG;
    }
#if DCOMP_HAS_XDG_TOPLEVEL_ICON
    if (win->icon_mgr && win->toplevel && win->shm) {
        if (win->current_icon) {
            xdg_toplevel_icon_v1_destroy(win->current_icon);
            win->current_icon = nullptr;
        }
        // xdg_toplevel_icon_v1 requires a strictly square, premultiplied ARGB8888 wl_shm buffer
        // (non-square buffers raise a fatal invalid_buffer protocol error).
        const uint32_t side = std::max(width, height);
        if (!wl_shm_create_buffer(win->shm, side, side, win->icon_buffer)) {
            return DCOMP_ERR_OUT_OF_MEMORY;
        }
        auto* dst = static_cast<uint8_t*>(win->icon_buffer.data);
        std::memset(dst, 0, static_cast<size_t>(side) * side * 4u);
        const uint32_t ox = (side - width) / 2u;
        const uint32_t oy = (side - height) / 2u;
        for (uint32_t y = 0; y < height; ++y) {
            const uint8_t* src_row = bgra_pixels + static_cast<size_t>(y) * width * 4u;
            uint8_t* dst_row = dst + (static_cast<size_t>(y + oy) * side + ox) * 4u;
            for (uint32_t x = 0; x < width; ++x) {
                const uint32_t b = src_row[x * 4u + 0];
                const uint32_t g = src_row[x * 4u + 1];
                const uint32_t r = src_row[x * 4u + 2];
                const uint32_t a = src_row[x * 4u + 3];
                dst_row[x * 4u + 0] = static_cast<uint8_t>((b * a + 127u) / 255u);
                dst_row[x * 4u + 1] = static_cast<uint8_t>((g * a + 127u) / 255u);
                dst_row[x * 4u + 2] = static_cast<uint8_t>((r * a + 127u) / 255u);
                dst_row[x * 4u + 3] = static_cast<uint8_t>(a);
            }
        }
        win->current_icon = xdg_toplevel_icon_manager_v1_create_icon(win->icon_mgr);
        if (win->current_icon) {
            xdg_toplevel_icon_v1_add_buffer(win->current_icon, win->icon_buffer.buffer, 1);
            xdg_toplevel_icon_manager_v1_set_icon(win->icon_mgr, win->toplevel, win->current_icon);
            if (win->display) wl_display_flush(win->display);
        }
    }
#endif
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_get_placement(DcompWindow* win, DcompWindowPlacement* out_placement) {
    if (!win || !out_placement || out_placement->struct_size < sizeof(DcompWindowPlacement)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    out_placement->x = 0;
    out_placement->y = 0;
    out_placement->width = static_cast<int32_t>(win->width_px);
    out_placement->height = static_cast<int32_t>(win->height_px);
    out_placement->mode = win->fullscreen
        ? DCOMP_PLACEMENT_FULLSCREEN
        : (win->maximized ? DCOMP_PLACEMENT_MAXIMIZED : (win->minimized ? DCOMP_PLACEMENT_MINIMIZED : DCOMP_PLACEMENT_NORMAL));
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_set_placement(DcompWindow* win, const DcompWindowPlacement* placement) {
    if (!win || !placement || placement->struct_size < sizeof(DcompWindowPlacement)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    DcompResult res = DCOMP_OK;
    if (placement->mode == DCOMP_PLACEMENT_NORMAL && placement->width > 0 && placement->height > 0) {
        dcomp_window_set_placement_mode(win, DCOMP_PLACEMENT_NORMAL);
        res = dcomp_window_set_bounds_px(
            win, placement->x, placement->y,
            static_cast<uint32_t>(placement->width),
            static_cast<uint32_t>(placement->height)
        );
    } else {
        if (!win->mapped && placement->width > 0 && placement->height > 0) {
            res = dcomp_window_set_bounds_px(
                win, placement->x, placement->y,
                static_cast<uint32_t>(placement->width),
                static_cast<uint32_t>(placement->height)
            );
        }
        dcomp_window_set_placement_mode(win, placement->mode);
    }
    return res;
}

DCOMP_API DcompResult dcomp_window_set_bounds_px(
    DcompWindow* win,
    int32_t x,
    int32_t y,
    uint32_t width_px,
    uint32_t height_px
) {
    (void)x;
    (void)y;
    if (!win || width_px == 0 || height_px == 0) return DCOMP_ERR_INVALID_ARG;

    // Respect xdg-shell contract: never override compositor-enforced maximized/fullscreen geometry
    if (win->maximized || win->fullscreen) {
        return DCOMP_OK;
    }

    uint32_t w = width_px;
    uint32_t h = height_px;
    if (win->min_width_px > 0 && w < win->min_width_px) w = win->min_width_px;
    if (win->min_height_px > 0 && h < win->min_height_px) h = win->min_height_px;
    if (win->max_width_px > 0 && w > win->max_width_px) w = win->max_width_px;
    if (win->max_height_px > 0 && h > win->max_height_px) h = win->max_height_px;

    win->width_px = w;
    win->height_px = h;
    win->logical_width = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(w / win->dpi_scale)));
    win->logical_height = std::max<uint32_t>(1u, static_cast<uint32_t>(std::lround(h / win->dpi_scale)));
    win->saved_normal_logical_w = win->logical_width;
    win->saved_normal_logical_h = win->logical_height;
    win->last_notified_width_px = win->width_px;
    win->last_notified_height_px = win->height_px;
    win->last_notified_dpi_scale = win->dpi_scale;

    if (win->xdg_surf) {
        xdg_surface_set_window_geometry(
            win->xdg_surf, 0, 0,
            static_cast<int32_t>(win->logical_width),
            static_cast<int32_t>(win->logical_height)
        );
    }

    if (win->on_sync_resize) {
        win->on_sync_resize(win->user_data, win->width_px, win->height_px, win->dpi_scale);
    } else {
        dcomp_window_resize_swapchain(win, win->width_px, win->height_px);
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_get_client_rect_screen(
    DcompWindow* win,
    int32_t* out_left,
    int32_t* out_top,
    int32_t* out_right,
    int32_t* out_bottom
) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    // Wayland intentionally does not expose global screen coordinates to clients; report surface-local bounds
    if (out_left) *out_left = 0;
    if (out_top) *out_top = 0;
    if (out_right) *out_right = static_cast<int32_t>(win->width_px);
    if (out_bottom) *out_bottom = static_cast<int32_t>(win->height_px);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_clipboard_get_text(
    DcompWindow* win,
    uint16_t* out_utf16,
    uint32_t cap_chars,
    uint32_t* out_len_chars
) {
    if (!win) return DCOMP_ERR_INVALID_ARG;

    std::vector<uint16_t> u16;
    if (win->owned_selection_source) {
        // Fast path: we currently own the Wayland clipboard selection (avoids self-pipe deadlock)
        u16 = utf8_to_utf16(win->owned_clipboard_utf8);
    } else if (win->current_selection_offer && !win->offer_preferred_mime.empty() && win->display) {
        // Reuse cached transfer from the immediately preceding length-probe call for the same offer
        if (win->cached_clip_valid && win->cached_clip_offer == win->current_selection_offer &&
            out_utf16 != nullptr && cap_chars > 0) {
            u16 = win->cached_clip_utf16;
        } else {
            int fds[2]{-1, -1};
            if (pipe2(fds, O_CLOEXEC | O_NONBLOCK) != 0) return DCOMP_ERR_WIN32;
            wl_data_offer_receive(win->current_selection_offer, win->offer_preferred_mime.c_str(), fds[1]);
            close(fds[1]);
            wl_display_flush(win->display);

            std::string utf8;
            struct pollfd pfd{};
            pfd.fd = fds[0];
            pfd.events = POLLIN;
            char buf[8192];
            bool saw_eof = false;
            const uint64_t deadline = wl_now_ms() + 1000ull;
            while (true) {
                const uint64_t now = wl_now_ms();
                if (now >= deadline) break;
                const int rem = static_cast<int>(deadline - now);
                int r = poll(&pfd, 1, std::max(1, rem));
                if (r < 0 && errno == EINTR) continue;
                if (r <= 0) break;
                if (pfd.revents & POLLIN) {
                    ssize_t n = read(fds[0], buf, sizeof(buf));
                    if (n > 0) {
                        utf8.append(buf, static_cast<size_t>(n));
                    } else if (n == 0) {
                        saw_eof = true;
                        break;
                    } else if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
                        break;
                    }
                } else if (pfd.revents & POLLHUP) {
                    saw_eof = true;
                    break;
                } else {
                    break;
                }
            }
            close(fds[0]);
            if (!saw_eof) {
                // Do not return silently truncated text on timeout
                if (out_len_chars) *out_len_chars = 0;
                return DCOMP_ERR_WIN32;
            }
            u16 = utf8_to_utf16(utf8);
            win->cached_clip_offer = win->current_selection_offer;
            win->cached_clip_utf16 = u16;
            win->cached_clip_valid = true;
        }
    } else {
        if (out_len_chars) *out_len_chars = 0;
        return DCOMP_ERR_NOT_FOUND;
    }

    const uint32_t len = static_cast<uint32_t>(u16.size());
    if (out_len_chars) *out_len_chars = len;
    if (!out_utf16 || cap_chars == 0) return DCOMP_OK;
    if (cap_chars < len + 1) return DCOMP_ERR_BUFFER_TOO_SMALL;
    if (len > 0) std::memcpy(out_utf16, u16.data(), len * sizeof(uint16_t));
    out_utf16[len] = 0;
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_clipboard_set_text(
    DcompWindow* win,
    const uint16_t* text_utf16,
    uint32_t len_chars
) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    win->cached_clip_valid = false;
    win->cached_clip_offer = nullptr;
    win->cached_clip_utf16.clear();
    win->owned_clipboard_utf8 = (text_utf16 && len_chars > 0)
        ? utf16_to_utf8(text_utf16, static_cast<int32_t>(len_chars))
        : "";

    if (win->data_device_manager && win->data_device) {
        if (win->owned_selection_source) {
            wl_data_source_destroy(win->owned_selection_source);
            win->owned_selection_source = nullptr;
        }
        wl_data_source* src = wl_data_device_manager_create_data_source(win->data_device_manager);
        if (src) {
            wl_data_source_add_listener(src, &kDataSourceListener, win);
            wl_data_source_offer(src, "text/plain;charset=utf-8");
            wl_data_source_offer(src, "UTF8_STRING");
            wl_data_source_offer(src, "text/plain");
            wl_data_device_set_selection(win->data_device, src, win->last_input_serial);
            win->owned_selection_source = src;
            if (win->display) wl_display_flush(win->display);
        }
    }
    return DCOMP_OK;
}

static bool is_allowed_uri_scheme_utf8(const std::string& uri) {
    auto starts_ci = [&](const char* prefix) {
        const size_t n = std::strlen(prefix);
        if (uri.size() < n) return false;
        for (size_t i = 0; i < n; ++i) {
            char a = uri[i];
            if (a >= 'A' && a <= 'Z') a = static_cast<char>(a - 'A' + 'a');
            if (a != prefix[i]) return false;
        }
        return true;
    };
    return starts_ci("http://") || starts_ci("https://") || starts_ci("mailto:");
}

DCOMP_API DcompResult dcomp_open_uri(const uint16_t* uri_utf16) {
    if (!uri_utf16) return DCOMP_ERR_INVALID_ARG;
    std::string uri = utf16_to_utf8(uri_utf16);
    if (uri.empty() || !is_allowed_uri_scheme_utf8(uri)) return DCOMP_ERR_INVALID_ARG;

    // Defense-in-depth native fallback using posix_spawn (Kotlin host prefers ProcessBuilder on Linux)
    char prog[] = "xdg-open";
    std::vector<char> arg_buf(uri.begin(), uri.end());
    arg_buf.push_back('\0');
    char* argv[] = { prog, arg_buf.data(), nullptr };
    pid_t pid = 0;
    const int rc = posix_spawnp(&pid, prog, nullptr, nullptr, argv, environ);
    return (rc == 0) ? DCOMP_OK : DCOMP_ERR_WIN32;
}

DCOMP_API uint64_t dcomp_window_get_hwnd(DcompWindow* win) {
    if (!win || !win->surface) return 0;
    return ptr_to_u64(win->surface);
}

DCOMP_API uint32_t dcomp_get_wheel_scroll_lines(void) {
    return 3u;
}

static void activation_token_done(void* data, xdg_activation_token_v1* token, const char* token_str) {
    auto* win = static_cast<DcompWindow*>(data);
    if (win) {
        auto& vec = win->pending_activation_tokens;
        vec.erase(std::remove(vec.begin(), vec.end(), token), vec.end());
        if (!win->closing && win->visible && win->activation_mgr && win->surface && token_str && *token_str) {
            if (win->mapped) {
                xdg_activation_v1_activate(win->activation_mgr, token_str, win->surface);
                if (win->display) wl_display_flush(win->display);
            } else if (win->pending_activation_token.empty()) {
                win->pending_activation_token = token_str;
            }
        }
    }
    if (token) {
        xdg_activation_token_v1_destroy(token);
    }
}

static const xdg_activation_token_v1_listener kActivationTokenListener = {
    .done = activation_token_done,
};

DCOMP_API int32_t dcomp_window_bring_to_front(DcompWindow* win, const uint16_t* activation_token_utf16) {
    if (!win || !win->surface || !win->display || !win->activation_mgr) return 0;

    // 1. Explicit activation token forwarded from a second instance or launcher.
    //    If the surface is not yet mapped (e.g. awaiting async remap configure), queue it until first map.
    if (activation_token_utf16) {
        std::string token = utf16_to_utf8(activation_token_utf16);
        if (!token.empty()) {
            if (win->mapped) {
                win->pending_activation_token.clear();
                xdg_activation_v1_activate(win->activation_mgr, token.c_str(), win->surface);
                wl_display_flush(win->display);
            } else {
                win->pending_activation_token = std::move(token);
            }
            return 1;
        }
    }

    // 2. Consume launcher XDG_ACTIVATION_TOKEN once if already mapped (otherwise it activates on next map)
    if (!win->pending_activation_token.empty()) {
        if (win->mapped) {
            xdg_activation_v1_activate(win->activation_mgr, win->pending_activation_token.c_str(), win->surface);
            win->pending_activation_token.clear();
            wl_display_flush(win->display);
        }
        return 1;
    }

    // 3. Unauthorized raise: best-effort self-token request when mapped and an input serial exists
    if (win->mapped && win->seat && win->last_input_serial != 0) {
        xdg_activation_token_v1* token = xdg_activation_v1_get_activation_token(win->activation_mgr);
        if (token) {
            xdg_activation_token_v1_add_listener(token, &kActivationTokenListener, win);
            xdg_activation_token_v1_set_serial(token, win->last_input_serial, win->seat);
            xdg_activation_token_v1_set_surface(token, win->surface);
            if (!win->app_id_utf8.empty()) {
                xdg_activation_token_v1_set_app_id(token, win->app_id_utf8.c_str());
            }
            win->pending_activation_tokens.push_back(token);
            xdg_activation_token_v1_commit(token);
            wl_display_flush(win->display);
        }
    }
    return 0;
}

DCOMP_API int32_t dcomp_window_get_decoration_mode(DcompWindow* win) {
    if (!win) return DCOMP_DECORATION_NONE;
    return win->decoration_mode;
}

DCOMP_API int32_t dcomp_window_is_configured(DcompWindow* win) {
    return (win && win->configured && !win->awaiting_remap_configure) ? 1 : 0;
}

static uint32_t consume_active_gesture_serial(DcompWindow* win, bool& out_was_touch) {
    out_was_touch = false;
    if (!win || win->active_gesture_serial == 0) return 0;
    uint32_t serial = 0;
    if (win->active_gesture_is_touch) {
        auto it = win->active_touch_serials.find(win->active_gesture_id);
        if (it != win->active_touch_serials.end() && it->second == win->active_gesture_serial) {
            serial = it->second;
            win->active_touch_serials.erase(it);
            out_was_touch = true;
        }
    } else {
        const uint32_t btn = static_cast<uint32_t>(win->active_gesture_id);
        auto it = win->active_pointer_button_serials.find(btn);
        if (it != win->active_pointer_button_serials.end() && it->second == win->active_gesture_serial) {
            serial = it->second;
            win->active_pointer_button_serials.erase(it);
        }
    }
    win->active_gesture_serial = 0;
    return serial;
}

DCOMP_API void dcomp_window_begin_move(DcompWindow* win) {
    if (!win || !win->toplevel || !win->seat || !win->display || win->fullscreen) return;
    bool was_touch = false;
    const uint32_t serial = consume_active_gesture_serial(win, was_touch);
    if (serial == 0) return;
    if (!was_touch) win->active_mouse_buttons = 0;
    xdg_toplevel_move(win->toplevel, win->seat, serial);
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_begin_resize(DcompWindow* win, int32_t edge) {
    if (!win || !win->toplevel || !win->seat || !win->display || win->fullscreen || !win->resizable) return;
    switch (edge) {
        case DCOMP_RESIZE_EDGE_TOP:
        case DCOMP_RESIZE_EDGE_BOTTOM:
        case DCOMP_RESIZE_EDGE_LEFT:
        case DCOMP_RESIZE_EDGE_RIGHT:
        case DCOMP_RESIZE_EDGE_TOP_LEFT:
        case DCOMP_RESIZE_EDGE_TOP_RIGHT:
        case DCOMP_RESIZE_EDGE_BOTTOM_LEFT:
        case DCOMP_RESIZE_EDGE_BOTTOM_RIGHT:
            break;
        default:
            return;
    }
    bool was_touch = false;
    const uint32_t serial = consume_active_gesture_serial(win, was_touch);
    if (serial == 0) return;
    if (!was_touch) win->active_mouse_buttons = 0;
    xdg_toplevel_resize(win->toplevel, win->seat, serial, static_cast<uint32_t>(edge));
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_show_window_menu(DcompWindow* win, int32_t x_px, int32_t y_px) {
    if (!win || !win->toplevel || !win->seat || !win->display) return;
    bool was_touch = false;
    const uint32_t serial = consume_active_gesture_serial(win, was_touch);
    if (serial == 0) return;
    const float s = (win->dpi_scale > 0.0f) ? win->dpi_scale : 1.0f;
    const int32_t lx = static_cast<int32_t>(std::lround(x_px / s));
    const int32_t ly = static_cast<int32_t>(std::lround(y_px / s));
    if (!was_touch) win->active_mouse_buttons = 0;
    xdg_toplevel_show_window_menu(win->toplevel, win->seat, serial, lx, ly);
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_ime_callback(DcompWindow* win, DcompImeCallback on_ime, void* user_data) {
    if (!win) return;
    win->on_ime = on_ime;
    win->ime_user_data = user_data;
}

DCOMP_API void dcomp_window_set_ime_enabled(DcompWindow* win, int32_t enabled, int32_t purpose) {
    if (!win) return;
    const bool want_enabled = (enabled != 0);
    const bool changed = (want_enabled != win->ime_enabled) || (purpose != win->ime_purpose);
    win->ime_enabled = want_enabled;
    win->ime_purpose = purpose;
    if (!win->text_input || !win->ime_surface_entered) return;
    if (want_enabled) {
        if (changed) {
            wl_ime_push_state(win, /*send_enable=*/true);
        }
    } else {
        win->ime_composing = false;
        zwp_text_input_v3_disable(win->text_input);
        zwp_text_input_v3_commit(win->text_input);
        if (win->display) wl_display_flush(win->display);
    }
}

DCOMP_API void dcomp_window_set_ime_cursor_rect(
    DcompWindow* win,
    int32_t x_px,
    int32_t y_px,
    int32_t width_px,
    int32_t height_px
) {
    if (!win) return;
    const int32_t w = std::max<int32_t>(1, width_px);
    const int32_t h = std::max<int32_t>(1, height_px);
    if (win->has_ime_cursor_rect &&
        win->ime_cursor_x_px == x_px && win->ime_cursor_y_px == y_px &&
        win->ime_cursor_w_px == w && win->ime_cursor_h_px == h) {
        return;
    }
    win->ime_cursor_x_px = x_px;
    win->ime_cursor_y_px = y_px;
    win->ime_cursor_w_px = w;
    win->ime_cursor_h_px = h;
    win->has_ime_cursor_rect = true;
    wl_ime_push_state(win, /*send_enable=*/false);
}

DCOMP_API void dcomp_window_reset_ime(DcompWindow* win) {
    if (!win) return;
    win->ime_composing = false;
    wl_ime_clear_pending(win);
    if (!win->text_input || !win->ime_surface_entered || !win->ime_enabled) return;
    zwp_text_input_v3_disable(win->text_input);
    zwp_text_input_v3_commit(win->text_input);
    wl_ime_push_state(win, /*send_enable=*/true);
}

DCOMP_API void dcomp_window_set_ime_surrounding_text(
    DcompWindow* win,
    const uint16_t* text_utf16,
    uint32_t text_len,
    int32_t cursor_utf16,
    int32_t anchor_utf16
) {
    if (!win) return;
    // Wayland zwp_text_input_v3 limits surrounding_text to 4000 UTF-8 bytes; clamp safely to 3800.
    std::string utf8;
    int32_t cursor_b = 0;
    int32_t anchor_b = 0;
    wl_encode_surrounding_utf8(text_utf16, text_len, cursor_utf16, anchor_utf16, 3800u, utf8, cursor_b, anchor_b);

    if (win->has_ime_surrounding &&
        win->ime_surrounding_utf8 == utf8 &&
        win->ime_surrounding_cursor_byte == cursor_b &&
        win->ime_surrounding_anchor_byte == anchor_b) {
        return;
    }
    win->ime_surrounding_utf8 = std::move(utf8);
    win->ime_surrounding_cursor_byte = cursor_b;
    win->ime_surrounding_anchor_byte = anchor_b;
    win->has_ime_surrounding = true;
    wl_ime_push_state(win, /*send_enable=*/false);
}
