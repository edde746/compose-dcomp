#include "wl_host_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/input-event-codes.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#include <xkbcommon/xkbcommon-keysyms.h>

#include <algorithm>
#include <charconv>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <utility>

// libwayland's default per-message limit is 4096 bytes including the header; exceeding it kills the connection.
constexpr size_t kMaxWireStringBytes = 4000;

// ---- Monotonic time, event & string helpers ----

uint64_t wl_now_ms() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000ull + static_cast<uint64_t>(ts.tv_nsec) / 1000000ull;
}

void wl_emit_event(DcompWindow* win, const DcompEvent& ev) {
    if (!win || !win->on_event) return;
    DcompEvent copy = ev;
    if (copy.timestamp_ms == 0) {
        copy.timestamp_ms = wl_now_ms();
    }
    win->on_event(win->user_data, &copy);
}

// Widens a compositor timestamp (32-bit ms, undefined base) onto our 64-bit monotonic clock. A compositor
// using another clock yields an implausible age; delivery time is used then.
static uint64_t event_time_ms(uint32_t time_ms) {
    const uint64_t now = wl_now_ms();
    const uint32_t age = static_cast<uint32_t>(now) - time_ms;
    return (age < 60000u) ? now - age : now;
}

static DcompEvent input_event(const DcompWindow* win, DcompEventType type, uint64_t time_ms) {
    DcompEvent ev{};
    ev.type = type;
    ev.modifiers = win->modifiers;
    ev.buttons_mask = win->active_mouse_buttons;
    ev.f0 = win->pointer_x_px;
    ev.f1 = win->pointer_y_px;
    ev.timestamp_ms = time_ms;
    return ev;
}

static void emit_state_changed(DcompWindow* win, int32_t mode) {
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_STATE_CHANGED;
    ev.i0 = mode;
    wl_emit_event(win, ev);
}

static std::string wire_string(const uint16_t* utf16) {
    std::string s = wl_utf16_to_utf8(utf16);
    if (s.size() > kMaxWireStringBytes) {
        size_t end = kMaxWireStringBytes;
        while (end > 0 && (static_cast<uint8_t>(s[end]) & 0xC0u) == 0x80u) --end;
        s.resize(end);
    }
    return s;
}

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

static void update_cursor(DcompWindow* win) {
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

    const int32_t int_scale = static_cast<int32_t>((win->scale120 + 119u) / 120u);
    if ((!win->cursor_theme || win->cursor_theme_scale != int_scale) && win->shm) {
        if (win->cursor_theme) {
            wl_cursor_theme_destroy(win->cursor_theme);
            win->cursor_theme = nullptr;
        }
        int size = 24;
        if (const char* env_size = std::getenv("XCURSOR_SIZE")) {
            int parsed = 0;
            const auto res = std::from_chars(env_size, env_size + std::strlen(env_size), parsed);
            if (res.ec == std::errc() && parsed > 0 && parsed <= 256) size = parsed;
        }
        win->cursor_theme = wl_cursor_theme_load(std::getenv("XCURSOR_THEME"), size * int_scale, win->shm);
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

    // Themes return the nearest size they have; a buffer not divisible by its scale is a protocol error.
    int32_t buffer_scale = int_scale;
    while (img->width % static_cast<uint32_t>(buffer_scale) != 0 ||
           img->height % static_cast<uint32_t>(buffer_scale) != 0) {
        --buffer_scale;
    }
    wl_pointer_set_cursor(
        win->pointer,
        win->pointer_enter_serial,
        win->cursor_surface,
        static_cast<int32_t>(img->hotspot_x) / buffer_scale,
        static_cast<int32_t>(img->hotspot_y) / buffer_scale
    );
    wl_surface_set_buffer_scale(win->cursor_surface, buffer_scale);
    wl_surface_attach(win->cursor_surface, buf, 0, 0);
    wl_surface_damage_buffer(win->cursor_surface, 0, 0, static_cast<int32_t>(img->width), static_cast<int32_t>(img->height));
    wl_surface_commit(win->cursor_surface);
}

// ---- Size & scale ----

// fractional-scale-v1 defines the buffer size as round_half_up(logical * scale120 / 120); float math is off by one
// for some sizes, which makes the compositor resample the window.
static uint32_t to_px(const DcompWindow* win, uint32_t logical) {
    return std::max<uint32_t>(1u, static_cast<uint32_t>((static_cast<uint64_t>(logical) * win->scale120 + 60u) / 120u));
}

static uint32_t to_logical(const DcompWindow* win, uint32_t px) {
    return std::max<uint32_t>(
        1u, static_cast<uint32_t>((static_cast<uint64_t>(px) * 120u + win->scale120 / 2u) / win->scale120)
    );
}

static bool is_normal_mode(const DcompWindow* win) {
    return !win->maximized && !win->fullscreen;
}

static void set_normal_size(DcompWindow* win, uint32_t logical_w, uint32_t logical_h) {
    win->normal_logical_w = logical_w;
    win->normal_logical_h = logical_h;
    if (is_normal_mode(win)) {
        win->logical_width = logical_w;
        win->logical_height = logical_h;
    }
}

static uint32_t clamp_px(uint32_t v, uint32_t min_px, uint32_t max_px) {
    v = std::max(v, min_px);
    return max_px > 0 ? std::min(v, max_px) : v;
}

static void apply_size_limits(DcompWindow* win) {
    if (!win->toplevel) return;
    auto limit = [win](uint32_t px) {
        return px == 0 ? 0 : static_cast<int32_t>(std::min<uint32_t>(to_logical(win, px), INT32_MAX));
    };
    int32_t min_w = limit(win->min_width_px);
    int32_t min_h = limit(win->min_height_px);
    int32_t max_w = limit(win->max_width_px);
    int32_t max_h = limit(win->max_height_px);
    if (!win->resizable) {
        min_w = max_w = static_cast<int32_t>(win->normal_logical_w);
        min_h = max_h = static_cast<int32_t>(win->normal_logical_h);
    }
    xdg_toplevel_set_min_size(win->toplevel, min_w, min_h);
    xdg_toplevel_set_max_size(win->toplevel, max_w, max_h);
}

static void apply_window_geometry(DcompWindow* win) {
    if (!win->xdg_surf) return;
    xdg_surface_set_window_geometry(
        win->xdg_surf, 0, 0,
        static_cast<int32_t>(win->logical_width),
        static_cast<int32_t>(win->logical_height)
    );
}

// Re-derives *_px and dpi_scale; returns whether the host has to be told.
static bool update_metrics(DcompWindow* win) {
    const uint32_t w = to_px(win, win->logical_width);
    const uint32_t h = to_px(win, win->logical_height);
    const float scale = static_cast<float>(win->scale120) / 120.0f;
    const bool changed = w != win->width_px || h != win->height_px || scale != win->dpi_scale;
    win->width_px = w;
    win->height_px = h;
    win->dpi_scale = scale;
    return changed;
}

static void emit_resized(DcompWindow* win) {
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_RESIZED;
    ev.i0 = static_cast<int32_t>(win->width_px);
    ev.i1 = static_cast<int32_t>(win->height_px);
    ev.f0 = win->dpi_scale;
    wl_emit_event(win, ev);
}

// Holds the normal size to the limits; returns whether it changed.
static bool clamp_normal_size(DcompWindow* win) {
    auto clamp = [win](uint32_t logical, uint32_t min_px, uint32_t max_px) {
        const uint32_t px = to_px(win, logical);
        const uint32_t clamped = clamp_px(px, min_px, max_px);
        return clamped == px ? logical : to_logical(win, clamped);
    };
    const uint32_t w = clamp(win->normal_logical_w, win->min_width_px, win->max_width_px);
    const uint32_t h = clamp(win->normal_logical_h, win->min_height_px, win->max_height_px);
    if (w == win->normal_logical_w && h == win->normal_logical_h) return false;
    set_normal_size(win, w, h);
    return true;
}

static void set_scale(DcompWindow* win, uint32_t scale120) {
    win->scale_known = true;
    if (scale120 == win->scale120) {
        win->initial_w = win->initial_h = 0;
        return;
    }
    win->scale120 = scale120;
    // The host sets limits given in dp again for this scale, before a size is held to them.
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_DPI_CHANGED;
    ev.f0 = static_cast<float>(scale120) / 120.0f;
    win->changing_scale = true;
    wl_emit_event(win, ev);
    win->changing_scale = false;

    const uint32_t initial_w = std::exchange(win->initial_w, 0u);
    const uint32_t initial_h = std::exchange(win->initial_h, 0u);
    if (initial_w != 0) {
        win->provisional_w = win->normal_logical_w;
        win->provisional_h = win->normal_logical_h;
        set_normal_size(
            win,
            win->initial_in_px ? to_logical(win, initial_w) : initial_w,
            win->initial_in_px ? to_logical(win, initial_h) : initial_h
        );
        clamp_normal_size(win);
        apply_window_geometry(win);
    }
    apply_size_limits(win);
    if (update_metrics(win)) emit_resized(win);
}

// Integer scale from wl_output for compositors without fractional-scale-v1. Keeps the last scale while the
// surface is on no output (hidden, or its monitor was unplugged).
static void refresh_output_scale(DcompWindow* win) {
    if (win->fractional_scale) return;
    int32_t max_scale = 0;
    for (const auto& info : win->outputs) {
        if (info.entered) max_scale = std::max(max_scale, info.scale);
    }
    if (max_scale > 0) set_scale(win, static_cast<uint32_t>(max_scale) * 120u);
}

// ---- Wayland output listener ----

static void output_geometry(void*, wl_output*, int32_t, int32_t, int32_t, int32_t, int32_t, const char*, const char*, int32_t) {}
static void output_mode(void*, wl_output*, uint32_t, int32_t, int32_t, int32_t) {}
static void output_done(void* data, wl_output*) {
    refresh_output_scale(static_cast<DcompWindow*>(data));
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

static void set_output_entered(DcompWindow* win, wl_output* output, bool entered) {
    for (auto& info : win->outputs) {
        if (info.output == output) info.entered = entered;
    }
    refresh_output_scale(win);
}
static void surface_enter(void* data, wl_surface*, wl_output* output) {
    set_output_entered(static_cast<DcompWindow*>(data), output, true);
}
static void surface_leave(void* data, wl_surface*, wl_output* output) {
    set_output_entered(static_cast<DcompWindow*>(data), output, false);
}
// Since wl_surface v6; we bind v5 so that wl_output is the only integer scale source.
static void surface_preferred_buffer_scale(void*, wl_surface*, int32_t) {}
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
    if (scale120 != 0) set_scale(win, scale120);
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
    win->pending_tiled = false;
    win->pending_activated = false;

    if (states) {
        auto* p = static_cast<uint32_t*>(states->data);
        const size_t count = states->size / sizeof(uint32_t);
        for (size_t i = 0; i < count; ++i) {
            switch (p[i]) {
                case XDG_TOPLEVEL_STATE_MAXIMIZED:  win->pending_maximized = true; break;
                case XDG_TOPLEVEL_STATE_FULLSCREEN: win->pending_fullscreen = true; break;
                case XDG_TOPLEVEL_STATE_ACTIVATED:  win->pending_activated = true; break;
                case XDG_TOPLEVEL_STATE_TILED_LEFT:
                case XDG_TOPLEVEL_STATE_TILED_RIGHT:
                case XDG_TOPLEVEL_STATE_TILED_TOP:
                case XDG_TOPLEVEL_STATE_TILED_BOTTOM:
                    win->pending_tiled = true;
                    break;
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

static int32_t confirmed_mode(const DcompWindow* win) {
    if (win->fullscreen) return DCOMP_PLACEMENT_FULLSCREEN;
    if (win->maximized) return DCOMP_PLACEMENT_MAXIMIZED;
    return DCOMP_PLACEMENT_NORMAL;
}

static void xdg_surface_configure(void* data, xdg_surface* xdg_surf, uint32_t serial) {
    auto* win = static_cast<DcompWindow*>(data);
    xdg_surface_ack_configure(xdg_surf, serial);
    win->configured = true;

    const int32_t old_mode = confirmed_mode(win);
    // set_minimized is never confirmed; becoming active again is the only sign that the window was restored.
    const bool restored_from_minimize = win->minimized && win->pending_activated;
    if (restored_from_minimize) win->minimized = false;
    win->maximized = win->pending_maximized;
    win->fullscreen = win->pending_fullscreen;
    const int32_t new_mode = confirmed_mode(win);
    win->desired_mode = new_mode;

    bool has_size = win->pending_w > 0 && win->pending_h > 0;
    if (has_size && new_mode == DCOMP_PLACEMENT_NORMAL && win->provisional_w != 0) {
        // Sent before the compositor saw the size for the real scale.
        const bool late = static_cast<uint32_t>(win->pending_w) == win->provisional_w &&
            static_cast<uint32_t>(win->pending_h) == win->provisional_h;
        if (late && !win->pending_tiled) {
            has_size = false;
        } else {
            win->provisional_w = win->provisional_h = 0;
        }
    }
    const bool leaving = old_mode != DCOMP_PLACEMENT_NORMAL && new_mode == DCOMP_PLACEMENT_NORMAL;
    if (leaving && (!has_size || (win->normal_size_requested && !win->pending_tiled))) {
        win->logical_width = win->normal_logical_w;
        win->logical_height = win->normal_logical_h;
    } else if (has_size) {
        const uint32_t w = static_cast<uint32_t>(win->pending_w);
        const uint32_t h = static_cast<uint32_t>(win->pending_h);
        if (new_mode == DCOMP_PLACEMENT_NORMAL) {
            // A compositor echoing our own provisional size has not chosen one; keep waiting for the real scale.
            if (w != win->normal_logical_w || h != win->normal_logical_h) {
                win->initial_w = 0;
                win->initial_h = 0;
            }
            win->normal_logical_w = w;
            win->normal_logical_h = h;
        }
        win->logical_width = w;
        win->logical_height = h;
    }
    if (new_mode == DCOMP_PLACEMENT_NORMAL) win->normal_size_requested = false;
    const bool metrics_changed = update_metrics(win);
    apply_window_geometry(win);

    // State first, then size: the host renders synchronously from RESIZED and must draw with the new chrome.
    if (win->decorated && win->decoration_mode != win->pending_decoration_mode) {
        win->decoration_mode = win->pending_decoration_mode;
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_DECORATION_CHANGED;
        ev.i0 = win->decoration_mode;
        wl_emit_event(win, ev);
    }
    if (new_mode != old_mode || restored_from_minimize) emit_state_changed(win, new_mode);
    if (metrics_changed) {
        emit_resized(win);
    } else if (win->mapped) {
        // The ack takes effect with a commit, and no frame may follow. Sway holds back its layout until then.
        wl_surface_commit(win->surface);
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
}
static const zxdg_toplevel_decoration_v1_listener kDecorationListener = {
    .configure = decoration_configure,
};

// ---- wl_pointer listener ----

static void set_pointer_position(DcompWindow* win, wl_fixed_t sx, wl_fixed_t sy) {
    win->pointer_x_px = static_cast<float>(wl_fixed_to_double(sx)) * win->dpi_scale;
    win->pointer_y_px = static_cast<float>(wl_fixed_to_double(sy)) * win->dpi_scale;
}

static void release_all_buttons(DcompWindow* win) {
    win->active_mouse_buttons = 0;
    std::fill(std::begin(win->button_serials), std::end(win->button_serials), 0u);
    if (!win->press_is_touch) win->press_serial = 0;
}

static void end_pointer_focus(DcompWindow* win) {
    if (!win->pointer_inside) return;
    win->pointer_inside = false;
    release_all_buttons(win);
    wl_emit_event(win, input_event(win, DCOMP_EVENT_MOUSE_LEAVE, wl_now_ms()));
}

static void pointer_enter(void* data, wl_pointer*, uint32_t serial, wl_surface* surface, wl_fixed_t sx, wl_fixed_t sy) {
    auto* win = static_cast<DcompWindow*>(data);
    if (surface != win->surface) return;
    win->pointer_enter_serial = serial;
    win->last_input_serial = serial;
    win->pointer_inside = true;
    set_pointer_position(win, sx, sy);
    update_cursor(win);
    wl_emit_event(win, input_event(win, DCOMP_EVENT_MOUSE_MOVE, wl_now_ms()));
}

static void pointer_leave(void* data, wl_pointer*, uint32_t, wl_surface* surface) {
    auto* win = static_cast<DcompWindow*>(data);
    if (surface == win->surface) end_pointer_focus(win);
}

static void pointer_motion(void* data, wl_pointer*, uint32_t time_ms, wl_fixed_t sx, wl_fixed_t sy) {
    auto* win = static_cast<DcompWindow*>(data);
    set_pointer_position(win, sx, sy);
    wl_emit_event(win, input_event(win, DCOMP_EVENT_MOUSE_MOVE, event_time_ms(time_ms)));
}

static void pointer_button(void* data, wl_pointer*, uint32_t serial, uint32_t time_ms, uint32_t button, uint32_t state) {
    auto* win = static_cast<DcompWindow*>(data);
    win->last_input_serial = serial;

    int32_t btn_id = -1;
    uint32_t mask = 0;
    switch (button) {
        case BTN_LEFT:    btn_id = DCOMP_MOUSE_BUTTON_PRIMARY;   mask = DCOMP_BTN_PRIMARY;   break;
        case BTN_RIGHT:   btn_id = DCOMP_MOUSE_BUTTON_SECONDARY; mask = DCOMP_BTN_SECONDARY; break;
        case BTN_MIDDLE:  btn_id = DCOMP_MOUSE_BUTTON_TERTIARY;  mask = DCOMP_BTN_TERTIARY;  break;
        case BTN_BACK:
        case BTN_SIDE:    btn_id = DCOMP_MOUSE_BUTTON_BACK;      mask = DCOMP_BTN_BACK;      break;
        case BTN_FORWARD:
        case BTN_EXTRA:   btn_id = DCOMP_MOUSE_BUTTON_FORWARD;   mask = DCOMP_BTN_FORWARD;   break;
        default: return;
    }

    const bool down = (state == WL_POINTER_BUTTON_STATE_PRESSED);
    if (down) {
        win->active_mouse_buttons |= mask;
        win->button_serials[btn_id] = serial;
    } else {
        win->active_mouse_buttons &= ~mask;
        win->button_serials[btn_id] = 0;
        if (!win->press_is_touch && win->press_id == btn_id) win->press_serial = 0;
    }

    DcompEvent ev = input_event(win, DCOMP_EVENT_MOUSE_BUTTON, event_time_ms(time_ms));
    ev.i0 = btn_id;
    ev.i1 = down ? 1 : 0;
    wl_emit_event(win, ev);
}

static void reset_axis_frame(DcompWindow* win) {
    for (int axis = 0; axis < 2; ++axis) {
        win->axis_value[axis] = 0.0f;
        win->axis_v120[axis] = 0;
    }
    win->axis_source = WL_POINTER_AXIS_SOURCE_WHEEL;
    win->axis_time_ms = 0;
}

static void pointer_axis(void* data, wl_pointer*, uint32_t time_ms, uint32_t axis, wl_fixed_t value) {
    auto* win = static_cast<DcompWindow*>(data);
    if (axis > WL_POINTER_AXIS_HORIZONTAL_SCROLL) return;
    win->axis_value[axis] += static_cast<float>(wl_fixed_to_double(value));
    win->axis_time_ms = time_ms;
}

static void pointer_frame(void* data, wl_pointer*) {
    auto* win = static_cast<DcompWindow*>(data);
    const bool has_v120 = win->axis_v120[0] != 0 || win->axis_v120[1] != 0;
    if (has_v120 || win->axis_value[0] != 0.0f || win->axis_value[1] != 0.0f) {
        DcompEvent ev = input_event(win, DCOMP_EVENT_MOUSE_WHEEL, event_time_ms(win->axis_time_ms));
        const bool precise = !has_v120 && (win->axis_source == WL_POINTER_AXIS_SOURCE_FINGER ||
                                           win->axis_source == WL_POINTER_AXIS_SOURCE_CONTINUOUS);
        // Wheel notches come from v120; without it, compositors send about 15 logical units per notch.
        auto delta = [&](uint32_t axis) {
            if (precise) return win->axis_value[axis] * win->dpi_scale;
            return has_v120 ? static_cast<float>(win->axis_v120[axis]) / 120.0f : win->axis_value[axis] / 15.0f;
        };
        ev.i1 = 3; // lines per notch
        ev.flags = precise ? DCOMP_WHEEL_FLAG_PRECISE : 0u;
        ev.f2 = delta(WL_POINTER_AXIS_HORIZONTAL_SCROLL);
        ev.f3 = delta(WL_POINTER_AXIS_VERTICAL_SCROLL);
        wl_emit_event(win, ev);
    }
    reset_axis_frame(win);
}

static void pointer_axis_source(void* data, wl_pointer*, uint32_t source) {
    static_cast<DcompWindow*>(data)->axis_source = source;
}
static void pointer_axis_stop(void*, wl_pointer*, uint32_t, uint32_t) {}
static void pointer_axis_value120(void* data, wl_pointer*, uint32_t axis, int32_t value120) {
    auto* win = static_cast<DcompWindow*>(data);
    if (axis <= WL_POINTER_AXIS_HORIZONTAL_SCROLL) win->axis_v120[axis] += value120;
}
static void pointer_axis_discrete(void* data, wl_pointer* pointer, uint32_t axis, int32_t steps) {
    pointer_axis_value120(data, pointer, axis, steps * 120);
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
        const char* locale = std::getenv("LC_ALL");
        if (!locale || !*locale) locale = std::getenv("LC_CTYPE");
        if (!locale || !*locale) locale = std::getenv("LANG");
        if (!locale || !*locale) locale = "C";
        win->xkb_compose_tbl = xkb_compose_table_new_from_locale(win->xkb_ctx, locale, XKB_COMPOSE_COMPILE_NO_FLAGS);
        if (win->xkb_compose_tbl) {
            win->xkb_compose_st = xkb_compose_state_new(win->xkb_compose_tbl, XKB_COMPOSE_STATE_NO_FLAGS);
        }
    }
    xkb_keymap* km = xkb_keymap_new_from_string(
        win->xkb_ctx, map, XKB_KEYMAP_FORMAT_TEXT_V1, XKB_KEYMAP_COMPILE_NO_FLAGS
    );
    munmap(map, size);
    if (!km) return;

    if (win->xkb_st) { xkb_state_unref(win->xkb_st); win->xkb_st = nullptr; }
    if (win->xkb_km) { xkb_keymap_unref(win->xkb_km); win->xkb_km = nullptr; }
    win->xkb_km = km;
    win->xkb_st = xkb_state_new(km);
    win->pressed_keys.clear();
    if (win->xkb_compose_st) xkb_compose_state_reset(win->xkb_compose_st);
}

static void emit_focus_changed(DcompWindow* win) {
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_FOCUS_CHANGED;
    ev.i0 = win->focused ? 1 : 0;
    ev.modifiers = win->modifiers;
    wl_emit_event(win, ev);
}

// wl_keyboard.leave resets the whole logical keyboard state; no key-up or modifiers event follows.
static void end_keyboard_focus(DcompWindow* win) {
    if (!win->focused) return;
    win->focused = false;
    win->repeat_key = 0;
    win->next_repeat_ms = 0;
    win->pressed_keys.clear();
    win->modifiers = 0;
    if (win->xkb_st) xkb_state_update_mask(win->xkb_st, 0, 0, 0, 0, 0, 0);
    if (win->xkb_compose_st) xkb_compose_state_reset(win->xkb_compose_st);
    emit_focus_changed(win);
}

static void keyboard_enter(void* data, wl_keyboard*, uint32_t serial, wl_surface* surface, wl_array*) {
    auto* win = static_cast<DcompWindow*>(data);
    if (surface != win->surface) return;
    win->last_input_serial = serial;
    win->focused = true;
    emit_focus_changed(win);
}

static void keyboard_leave(void* data, wl_keyboard*, uint32_t, wl_surface* surface) {
    auto* win = static_cast<DcompWindow*>(data);
    if (surface == win->surface) end_keyboard_focus(win);
}

// Returns false if the key was spent here and did not reach the host.
static bool emit_xkb_key(DcompWindow* win, uint32_t evdev_key, bool down, uint64_t time_ms) {
    if (!win->xkb_st) return false;
    const xkb_keycode_t kc = evdev_key + 8u;
    const WlPressedKey key = wl_resolve_key(win->xkb_st, win->pressed_keys, evdev_key, down);

    const bool is_ctrl_or_meta = (win->modifiers & (DCOMP_MOD_CTRL | DCOMP_MOD_META)) != 0;
    const bool is_plain_alt = ((win->modifiers & DCOMP_MOD_ALT) != 0) && ((win->modifiers & DCOMP_MOD_ALT_GRAPH) == 0);

    // Resolve typed Unicode character(s) BEFORE emitting DCOMP_EVENT_KEY so key-down events carry the
    // typed codepoint in `reserved`; the key itself is reported without modifiers (AltGr+8 on a German layout is
    // key 8 typing '[').
    std::vector<uint32_t> typed_cps;
    if (down && !is_ctrl_or_meta && !is_plain_alt) {
        bool handled_by_compose = false;
        if (win->xkb_compose_st) {
            const xkb_keysym_t sym = xkb_state_key_get_one_sym(win->xkb_st, kc);
            if (xkb_compose_state_feed(win->xkb_compose_st, sym) == XKB_COMPOSE_FEED_ACCEPTED) {
                const xkb_compose_status st = xkb_compose_state_get_status(win->xkb_compose_st);
                if (st == XKB_COMPOSE_COMPOSING) {
                    handled_by_compose = true; // Dead key: waiting for follow-up character
                } else if (st == XKB_COMPOSE_COMPOSED) {
                    handled_by_compose = true;
                    char utf8_buf[64]{};
                    const int len = xkb_compose_state_get_utf8(win->xkb_compose_st, utf8_buf, sizeof(utf8_buf));
                    xkb_compose_state_reset(win->xkb_compose_st);
                    const std::string composed(utf8_buf, static_cast<size_t>(std::clamp(len, 0, 63)));
                    uint32_t cp = 0;
                    for (size_t i = 0; i < composed.size();) {
                        i += wl_decode_utf8(composed, i, cp);
                        if (cp >= 0x20u && cp != 0x7Fu) typed_cps.push_back(cp);
                    }
                } else if (st == XKB_COMPOSE_CANCELLED) {
                    handled_by_compose = true;
                    xkb_compose_state_reset(win->xkb_compose_st);
                    // Escape is spent on cancelling the dead key (as in GTK and Qt) and must not dismiss a popup too.
                    if (sym == XKB_KEY_Escape) return false;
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
    ev.i0 = key.vk;
    ev.i2 = key.loc;
    ev.i3 = down ? 1 : 0;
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
    return true;
}

static void keyboard_key(void* data, wl_keyboard*, uint32_t serial, uint32_t time_ms, uint32_t key, uint32_t state) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win) return;
    win->last_input_serial = serial;
    const bool down = (state == WL_KEYBOARD_KEY_STATE_PRESSED);
    const bool delivered = emit_xkb_key(win, key, down, event_time_ms(time_ms));

    if (down && delivered && win->xkb_km && win->repeat_rate > 0 && xkb_keymap_key_repeats(win->xkb_km, key + 8u)) {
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
    win->repeat_rate = rate;
    win->repeat_delay_ms = delay;
    if (rate <= 0) win->repeat_key = 0;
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

static void emit_touch(DcompWindow* win, int32_t id, int32_t phase, float px, float py, uint32_t time_ms) {
    DcompEvent ev = input_event(win, DCOMP_EVENT_POINTER_TOUCH, event_time_ms(time_ms));
    ev.i0 = id;
    ev.i1 = phase; // 1 = down, 2 = move, 3 = up
    ev.f0 = px;
    ev.f1 = py;
    ev.f2 = (phase == 3) ? 0.0f : 1.0f;
    wl_emit_event(win, ev);
}

static void touch_down(void* data, wl_touch*, uint32_t serial, uint32_t time_ms, wl_surface* surface, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    auto* win = static_cast<DcompWindow*>(data);
    if (surface != win->surface) return;
    win->last_input_serial = serial;
    const float px = static_cast<float>(wl_fixed_to_double(x)) * win->dpi_scale;
    const float py = static_cast<float>(wl_fixed_to_double(y)) * win->dpi_scale;
    win->active_touches[id] = {px, py, serial};
    emit_touch(win, id, 1, px, py, time_ms);
}

static void touch_up(void* data, wl_touch*, uint32_t serial, uint32_t time_ms, int32_t id) {
    auto* win = static_cast<DcompWindow*>(data);
    auto it = win->active_touches.find(id);
    if (it == win->active_touches.end()) return;
    const WlTouchContact contact = it->second;
    win->active_touches.erase(it);
    win->last_input_serial = serial;
    if (win->press_is_touch && win->press_id == id) win->press_serial = 0;
    emit_touch(win, id, 3, contact.x_px, contact.y_px, time_ms);
}

static void touch_motion(void* data, wl_touch*, uint32_t time_ms, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    auto* win = static_cast<DcompWindow*>(data);
    auto it = win->active_touches.find(id);
    if (it == win->active_touches.end()) return;
    const float px = static_cast<float>(wl_fixed_to_double(x)) * win->dpi_scale;
    const float py = static_cast<float>(wl_fixed_to_double(y)) * win->dpi_scale;
    it->second.x_px = px;
    it->second.y_px = py;
    emit_touch(win, id, 2, px, py, time_ms);
}

static void touch_frame(void*, wl_touch*) {}

static void cancel_touches(DcompWindow* win) {
    if (win->active_touches.empty()) return;
    win->active_touches.clear();
    if (win->press_is_touch) win->press_serial = 0;
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_POINTER_CANCEL;
    wl_emit_event(win, ev);
}

static void touch_cancel(void* data, wl_touch*) {
    cancel_touches(static_cast<DcompWindow*>(data));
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

// Losing a device does not guarantee a preceding leave/up/cancel, so end its focus here.
static void release_pointer(DcompWindow* win) {
    if (!win->pointer) return;
    if (win->cursor_shape_dev) {
        wp_cursor_shape_device_v1_destroy(win->cursor_shape_dev);
        win->cursor_shape_dev = nullptr;
    }
    if (wl_pointer_get_version(win->pointer) >= WL_POINTER_RELEASE_SINCE_VERSION) wl_pointer_release(win->pointer);
    else wl_pointer_destroy(win->pointer);
    win->pointer = nullptr;
    reset_axis_frame(win);
    end_pointer_focus(win);
}

static void release_keyboard(DcompWindow* win) {
    if (!win->keyboard) return;
    if (wl_keyboard_get_version(win->keyboard) >= WL_KEYBOARD_RELEASE_SINCE_VERSION) wl_keyboard_release(win->keyboard);
    else wl_keyboard_destroy(win->keyboard);
    win->keyboard = nullptr;
    end_keyboard_focus(win);
}

static void release_touch(DcompWindow* win) {
    if (!win->touch) return;
    if (wl_touch_get_version(win->touch) >= WL_TOUCH_RELEASE_SINCE_VERSION) wl_touch_release(win->touch);
    else wl_touch_destroy(win->touch);
    win->touch = nullptr;
    cancel_touches(win);
}

static void seat_capabilities(void* data, wl_seat* seat, uint32_t caps) {
    auto* win = static_cast<DcompWindow*>(data);

    if ((caps & WL_SEAT_CAPABILITY_POINTER) == 0) {
        release_pointer(win);
    } else if (!win->pointer) {
        win->pointer = wl_seat_get_pointer(seat);
        wl_pointer_add_listener(win->pointer, &kPointerListener, win);
        if (win->cursor_shape_mgr) {
            win->cursor_shape_dev = wp_cursor_shape_manager_v1_get_pointer(win->cursor_shape_mgr, win->pointer);
        }
    }

    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) == 0) {
        release_keyboard(win);
    } else if (!win->keyboard) {
        win->keyboard = wl_seat_get_keyboard(seat);
        wl_keyboard_add_listener(win->keyboard, &kKeyboardListener, win);
    }

    if ((caps & WL_SEAT_CAPABILITY_TOUCH) == 0) {
        release_touch(win);
    } else if (!win->touch) {
        win->touch = wl_seat_get_touch(seat);
        wl_touch_add_listener(win->touch, &kTouchListener, win);
    }
}

static void seat_name(void*, wl_seat*, const char*) {}

static const wl_seat_listener kSeatListener = {
    .capabilities = seat_capabilities,
    .name = seat_name,
};

// ---- wl_data_device / wl_data_offer / wl_data_source (Wayland Clipboard) ----

static int text_mime_rank(const DcompWindow* win, const char* mime) {
    if (!win->owned_mime.empty() && win->owned_mime == mime) return 4;
    if (std::strcmp(mime, "text/plain;charset=utf-8") == 0) return 3;
    if (std::strcmp(mime, "UTF8_STRING") == 0) return 2;
    if (std::strcmp(mime, "text/plain") == 0) return 1;
    return 0;
}

static void data_offer_offer(void* data, wl_data_offer* offer, const char* mime_type) {
    auto* win = static_cast<DcompWindow*>(data);
    std::string& best = win->offer_mimes[offer];
    if (text_mime_rank(win, mime_type) > text_mime_rank(win, best.c_str())) best = mime_type;
}

static void data_offer_source_actions(void*, wl_data_offer*, uint32_t) {}
static void data_offer_action(void*, wl_data_offer*, uint32_t) {}

static const wl_data_offer_listener kDataOfferListener = {
    .offer = data_offer_offer,
    .source_actions = data_offer_source_actions,
    .action = data_offer_action,
};

static void destroy_offer(DcompWindow* win, wl_data_offer* offer) {
    if (!offer) return;
    win->offer_mimes.erase(offer);
    wl_data_offer_destroy(offer);
}

static void set_selection_offer(DcompWindow* win, wl_data_offer* offer) {
    if (win->selection_offer != offer) destroy_offer(win, win->selection_offer);
    win->selection_offer = offer;
    win->selection_fetched = false;
    win->selection_utf16.clear();
}

static void data_device_data_offer(void* data, wl_data_device*, wl_data_offer* id) {
    auto* win = static_cast<DcompWindow*>(data);
    win->offer_mimes[id];
    wl_data_offer_add_listener(id, &kDataOfferListener, win);
}
static void data_device_enter(void* data, wl_data_device*, uint32_t, wl_surface*, wl_fixed_t, wl_fixed_t, wl_data_offer* id) {
    destroy_offer(static_cast<DcompWindow*>(data), id); // drag-and-drop is not supported
}
static void data_device_leave(void*, wl_data_device*) {}
static void data_device_motion(void*, wl_data_device*, uint32_t, wl_fixed_t, wl_fixed_t) {}
static void data_device_drop(void*, wl_data_device*) {}
static void data_device_selection(void* data, wl_data_device*, wl_data_offer* id) {
    auto* win = static_cast<DcompWindow*>(data);
    set_selection_offer(win, id);
    win->selection_is_own = id && !win->owned_mime.empty() && win->offer_mimes[id] == win->owned_mime;
}

// Compositors silently reject a selection whose input serial is older than the current selection's, without
// cancelling the source. So holding a source does not prove that the clipboard is ours.
static bool owns_selection(const DcompWindow* win) {
    return win->owned_selection_source && win->selection_is_own;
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

// Writes what the pipe accepts right now; returns true when finished (everything sent, or the reader is gone).
static bool advance_clipboard_write(WlClipboardWrite& w) {
    while (w.offset < w.text->size()) {
        const ssize_t n = write(w.fd, w.text->data() + w.offset, w.text->size() - w.offset);
        if (n > 0) {
            w.offset += static_cast<size_t>(n);
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else if (n < 0 && errno == EAGAIN) {
            return false;
        } else {
            break;
        }
    }
    return true;
}

static void data_source_send(void* data, wl_data_source*, const char*, int32_t fd) {
    auto* win = static_cast<DcompWindow*>(data);
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL, 0) | O_NONBLOCK);
    WlClipboardWrite w{fd, win->owned_clipboard_utf8, 0};
    if (advance_clipboard_write(w)) {
        close(fd);
    } else {
        win->clipboard_writes.push_back(std::move(w)); // continued from dcomp_window_wait_events
    }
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

struct WlTextInputSink final : WlImeSink {
    explicit WlTextInputSink(DcompWindow* w) : win(w) {}

    void enable() override { zwp_text_input_v3_enable(win->text_input); }
    void disable() override { zwp_text_input_v3_disable(win->text_input); }
    void set_content_type(uint32_t hint, uint32_t purpose) override {
        zwp_text_input_v3_set_content_type(win->text_input, hint, purpose);
    }
    void set_cursor_rectangle(int32_t x, int32_t y, int32_t w, int32_t h) override {
        zwp_text_input_v3_set_cursor_rectangle(win->text_input, x, y, w, h);
    }
    void set_surrounding_text(const char* utf8, int32_t cursor_byte, int32_t anchor_byte) override {
        zwp_text_input_v3_set_surrounding_text(win->text_input, utf8, cursor_byte, anchor_byte);
    }
    void set_text_change_cause(uint32_t cause) override {
        zwp_text_input_v3_set_text_change_cause(win->text_input, cause);
    }
    void commit() override { zwp_text_input_v3_commit(win->text_input); }
    void emit_update(const DcompImeUpdate& update) override {
        if (win->on_ime) win->on_ime(win->ime_user_data, &update);
    }

    DcompWindow* win;
};

static void text_input_enter(void* data, zwp_text_input_v3*, wl_surface* surface) {
    auto* win = static_cast<DcompWindow*>(data);
    if (surface != win->surface) return;
    WlTextInputSink sink(win);
    win->ime.on_enter(sink, win->dpi_scale);
}

static void text_input_leave(void* data, zwp_text_input_v3*, wl_surface* surface) {
    auto* win = static_cast<DcompWindow*>(data);
    if (surface != win->surface) return;
    WlTextInputSink sink(win);
    win->ime.on_leave(sink);
}

static void text_input_preedit_string(
    void* data, zwp_text_input_v3*, const char* text, int32_t cursor_begin, int32_t cursor_end
) {
    static_cast<DcompWindow*>(data)->ime.on_preedit(text, cursor_begin, cursor_end);
}

static void text_input_commit_string(void* data, zwp_text_input_v3*, const char* text) {
    static_cast<DcompWindow*>(data)->ime.on_commit_string(text);
}

static void text_input_delete_surrounding_text(void* data, zwp_text_input_v3*, uint32_t before_length, uint32_t after_length) {
    static_cast<DcompWindow*>(data)->ime.on_delete_surrounding(before_length, after_length);
}

static void text_input_done(void* data, zwp_text_input_v3*, uint32_t serial) {
    auto* win = static_cast<DcompWindow*>(data);
    WlTextInputSink sink(win);
    win->ime.on_done(sink, serial, win->dpi_scale);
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
    if (win->text_input || !win->text_input_mgr || !win->seat) return;
    win->text_input = zwp_text_input_manager_v3_get_text_input(win->text_input_mgr, win->seat);
    zwp_text_input_v3_add_listener(win->text_input, &kTextInputListener, win);
}

static void wl_ime_release(DcompWindow* win) {
    if (!win->text_input) return;
    WlTextInputSink sink(win);
    win->ime.on_text_input_destroyed(sink);
    zwp_text_input_v3_destroy(win->text_input);
    win->text_input = nullptr;
}

// ---- Seat-bound objects ----

// Seat and managers can be announced in any order, and a seat can come back after being removed.
static void bind_seat_objects(DcompWindow* win) {
    if (!win->seat) return;
    if (!win->data_device && win->data_device_manager) {
        win->data_device = wl_data_device_manager_get_data_device(win->data_device_manager, win->seat);
        wl_data_device_add_listener(win->data_device, &kDataDeviceListener, win);
    }
    wl_ime_try_create(win);
}

static void release_seat(DcompWindow* win) {
    if (!win->seat) return;
    wl_ime_release(win);
    release_pointer(win);
    release_keyboard(win);
    release_touch(win);
    set_selection_offer(win, nullptr);
    for (auto& entry : win->offer_mimes) wl_data_offer_destroy(entry.first);
    win->offer_mimes.clear();
    if (win->owned_selection_source) {
        wl_data_source_destroy(win->owned_selection_source);
        win->owned_selection_source = nullptr;
    }
    if (win->data_device) {
        if (wl_data_device_get_version(win->data_device) >= WL_DATA_DEVICE_RELEASE_SINCE_VERSION) {
            wl_data_device_release(win->data_device);
        } else {
            wl_data_device_destroy(win->data_device);
        }
        win->data_device = nullptr;
    }
    if (wl_seat_get_version(win->seat) >= WL_SEAT_RELEASE_SINCE_VERSION) wl_seat_release(win->seat);
    else wl_seat_destroy(win->seat);
    win->seat = nullptr;
    win->last_input_serial = 0;
}

static void release_output(wl_output* output) {
    if (wl_output_get_version(output) >= WL_OUTPUT_RELEASE_SINCE_VERSION) wl_output_release(output);
    else wl_output_destroy(output);
}

// ---- wl_registry listener ----

static void registry_global(void* data, wl_registry* reg, uint32_t name, const char* iface, uint32_t ver) {
    auto* win = static_cast<DcompWindow*>(data);
    if (!win || !iface) return;

    if (std::strcmp(iface, wl_compositor_interface.name) == 0) {
        win->compositor = static_cast<wl_compositor*>(
            wl_registry_bind(reg, name, &wl_compositor_interface, std::min<uint32_t>(ver, 5u))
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
        win->seat_name = name;
        wl_seat_add_listener(win->seat, &kSeatListener, win);
        bind_seat_objects(win);
    } else if (std::strcmp(iface, wl_data_device_manager_interface.name) == 0) {
        win->data_device_manager = static_cast<wl_data_device_manager*>(
            wl_registry_bind(reg, name, &wl_data_device_manager_interface, std::min<uint32_t>(ver, 3u))
        );
        bind_seat_objects(win);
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
        bind_seat_objects(win);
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
            win->outputs.push_back(WlOutputInfo{name, out});
            wl_output_add_listener(out, &kOutputListener, win);
        }
    }
}

static void registry_global_remove(void* data, wl_registry*, uint32_t name) {
    auto* win = static_cast<DcompWindow*>(data);
    if (win->seat && win->seat_name == name) {
        release_seat(win);
        return;
    }
    for (auto it = win->outputs.begin(); it != win->outputs.end(); ++it) {
        if (it->name == name) {
            release_output(it->output);
            win->outputs.erase(it);
            refresh_output_scale(win);
            return;
        }
    }
}

static const wl_registry_listener kRegistryListener = {
    .global = registry_global,
    .global_remove = registry_global_remove,
};

// ---- xdg_toplevel state ----

static void request_desired_mode(DcompWindow* win) {
    // Always sent: the confirmed flags lag behind requests that are still in flight.
    switch (win->desired_mode) {
        case DCOMP_PLACEMENT_FULLSCREEN:
            xdg_toplevel_set_fullscreen(win->toplevel, nullptr);
            break;
        case DCOMP_PLACEMENT_MAXIMIZED:
            xdg_toplevel_unset_fullscreen(win->toplevel);
            xdg_toplevel_set_maximized(win->toplevel);
            break;
        default:
            xdg_toplevel_unset_fullscreen(win->toplevel);
            xdg_toplevel_unset_maximized(win->toplevel);
            break;
    }
}

// Hiding destroys the xdg role and showing creates a new one. Remapping the old role is legal but fragile: acking a
// configure that was in flight during the unmap is fatal on wlroots, and Weston never configures the role again.
static void destroy_role(DcompWindow* win) {
    if (win->decoration) zxdg_toplevel_decoration_v1_destroy(win->decoration);
    if (win->toplevel) xdg_toplevel_destroy(win->toplevel);
    if (win->xdg_surf) xdg_surface_destroy(win->xdg_surf);
    win->decoration = nullptr;
    win->toplevel = nullptr;
    win->xdg_surf = nullptr;
}

static void create_role(DcompWindow* win) {
    win->xdg_surf = xdg_wm_base_get_xdg_surface(win->xdg_wm_base_obj, win->surface);
    xdg_surface_add_listener(win->xdg_surf, &kXdgSurfaceListener, win);
    win->toplevel = xdg_surface_get_toplevel(win->xdg_surf);
    xdg_toplevel_add_listener(win->toplevel, &kXdgToplevelListener, win);
    if (win->decoration_mgr) {
        win->decoration = zxdg_decoration_manager_v1_get_toplevel_decoration(win->decoration_mgr, win->toplevel);
        zxdg_toplevel_decoration_v1_add_listener(win->decoration, &kDecorationListener, win);
    }

    xdg_toplevel_set_title(win->toplevel, win->title_utf8.c_str());
    xdg_toplevel_set_app_id(win->toplevel, win->app_id_utf8.c_str());
    apply_size_limits(win);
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
    if (win->desired_mode != DCOMP_PLACEMENT_NORMAL) request_desired_mode(win);
    wl_surface_commit(win->surface);
}

static void destroy_activation_tokens(DcompWindow* win) {
    for (xdg_activation_token_v1* tok : win->pending_activation_tokens) xdg_activation_token_v1_destroy(tok);
    win->pending_activation_tokens.clear();
}

void wl_window_on_presented(DcompWindow* win) {
    if (win->mapped) return;
    win->mapped = true;
    if (!win->pending_activation_token.empty() && win->activation_mgr) {
        xdg_activation_v1_activate(win->activation_mgr, win->pending_activation_token.c_str(), win->surface);
        win->pending_activation_token.clear();
    }
    if (win->pending_minimize_after_map) {
        win->pending_minimize_after_map = false;
        win->minimized = true;
        xdg_toplevel_set_minimized(win->toplevel);
    }
}

// ---- Window Create & Destroy ----

static bool wait_until(DcompWindow* win, const bool& flag, uint64_t deadline_ms) {
    while (!flag) {
        const uint64_t now = wl_now_ms();
        if (now >= deadline_ms) return false;
        if (dcomp_window_wait_events(win, static_cast<uint32_t>(deadline_ms - now), 0, nullptr) != DCOMP_OK) return false;
    }
    return true;
}

static void roundtrip_done(void* data, wl_callback*, uint32_t) {
    *static_cast<bool*>(data) = true;
}
static const wl_callback_listener kRoundtripListener = { .done = roundtrip_done };

static bool roundtrip(DcompWindow* win, uint64_t deadline_ms) {
    bool done = false;
    wl_callback* cb = wl_display_sync(win->display);
    wl_callback_add_listener(cb, &kRoundtripListener, &done);
    const bool ok = wait_until(win, done, deadline_ms);
    wl_callback_destroy(cb);
    return ok;
}

DCOMP_API DcompResult dcomp_window_create(const DcompWindowConfig* cfg, DcompWindow** out_win) {
    if (!cfg || !out_win || cfg->struct_size < sizeof(DcompWindowConfig) || !g_wl_state.initialized) {
        return DCOMP_ERR_INVALID_ARG;
    }
    const DcompWindowPlacement* placement = cfg->initial_placement;
    if (placement && (placement->struct_size < sizeof(DcompWindowPlacement) ||
                      placement->width <= 0 || placement->height <= 0)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_win = nullptr;

    auto* win = new (std::nothrow) DcompWindow();
    if (!win) return DCOMP_ERR_OUT_OF_MEMORY;
    ++g_wl_state.live_windows;

    win->resizable = (cfg->resizable != 0);
    win->decorated = (cfg->decorated != 0);
    if (cfg->title_utf16) win->title_utf8 = wire_string(cfg->title_utf16);

    // The launcher's token is single-use. The environment is left alone: other threads read it concurrently.
    static bool launch_token_consumed = false;
    if (const char* token = std::getenv("XDG_ACTIVATION_TOKEN"); token && !launch_token_consumed) {
        win->pending_activation_token = token;
    }
    launch_token_consumed = true;

    win->wake_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    win->display = wl_display_connect(nullptr);
    if (win->wake_fd < 0 || !win->display) {
        std::fprintf(stderr, "[dcomp_host][wl] wl_display_connect failed (is WAYLAND_DISPLAY set?)\n");
        dcomp_window_destroy(win);
        return DCOMP_ERR_WIN32;
    }

    const uint64_t deadline_ms = wl_now_ms() + 10000ull;
    win->registry = wl_display_get_registry(win->display);
    wl_registry_add_listener(win->registry, &kRegistryListener, win);
    // The first roundtrip delivers the globals, the second the initial events of what we bound.
    if (!roundtrip(win, deadline_ms) || !roundtrip(win, deadline_ms)) {
        std::fprintf(stderr, "[dcomp_host][wl] Compositor did not answer the registry roundtrip\n");
        dcomp_window_destroy(win);
        return DCOMP_ERR_WIN32;
    }

    if (!win->compositor || !win->xdg_wm_base_obj) {
        std::fprintf(stderr, "[dcomp_host][wl] Missing mandatory Wayland globals (wl_compositor or xdg_wm_base)\n");
        dcomp_window_destroy(win);
        return DCOMP_ERR_WIN32;
    }

    // Best guess until the compositor reports the surface's scale: the one all outputs agree on.
    if (!win->outputs.empty() &&
        std::all_of(win->outputs.begin(), win->outputs.end(), [win](const WlOutputInfo& o) {
            return o.scale == win->outputs.front().scale;
        })) {
        win->scale120 = static_cast<uint32_t>(win->outputs.front().scale) * 120u;
    }
    if (placement) {
        win->initial_w = static_cast<uint32_t>(placement->width);
        win->initial_h = static_cast<uint32_t>(placement->height);
        win->initial_in_px = true;
        set_normal_size(win, to_logical(win, win->initial_w), to_logical(win, win->initial_h));
        if (placement->mode == DCOMP_PLACEMENT_MAXIMIZED || placement->mode == DCOMP_PLACEMENT_FULLSCREEN) {
            win->desired_mode = placement->mode;
        }
        win->pending_minimize_after_map = placement->mode == DCOMP_PLACEMENT_MINIMIZED;
    } else {
        win->initial_w = std::max<uint32_t>(1u, cfg->width_dp);
        win->initial_h = std::max<uint32_t>(1u, cfg->height_dp);
        set_normal_size(win, win->initial_w, win->initial_h);
    }

    win->surface = wl_compositor_create_surface(win->compositor);
    wl_surface_add_listener(win->surface, &kSurfaceListener, win);
    if (win->viewporter) {
        win->viewport = wp_viewporter_get_viewport(win->viewporter, win->surface);
        if (win->fractional_scale_mgr) {
            win->fractional_scale = wp_fractional_scale_manager_v1_get_fractional_scale(
                win->fractional_scale_mgr, win->surface
            );
            wp_fractional_scale_v1_add_listener(win->fractional_scale, &kFractionalScaleListener, win);
        }
    }

    if (win->decorated) {
        // Without zxdg_decoration_manager_v1 (e.g. GNOME) the frame has to be drawn client-side.
        win->decoration_mode = win->decoration_mgr ? DCOMP_DECORATION_SERVER_SIDE : DCOMP_DECORATION_CLIENT_SIDE;
    }
    win->pending_decoration_mode = win->decoration_mode;

    create_role(win);
    if (!wait_until(win, win->configured, deadline_ms)) {
        std::fprintf(stderr, "[dcomp_host][wl] No initial xdg_surface.configure from the compositor\n");
        dcomp_window_destroy(win);
        return DCOMP_ERR_WIN32;
    }

    const DcompResult egl_res = wl_egl_init(win);
    if (egl_res != DCOMP_OK) {
        dcomp_window_destroy(win);
        return egl_res;
    }
    wl_portal_init(win);

    *out_win = win;
    return DCOMP_OK;
}

DCOMP_API void dcomp_window_destroy(DcompWindow* win) {
    if (!win) return;
    win->on_event = nullptr;
    win->on_ime = nullptr;

    wl_portal_destroy(win);
    destroy_activation_tokens(win);
    wl_planes_orphan_all(win);
    wl_egl_destroy(win);
    release_seat(win);
    for (const WlClipboardWrite& w : win->clipboard_writes) close(w.fd);

#if DCOMP_HAS_XDG_TOPLEVEL_ICON
    if (win->current_icon) xdg_toplevel_icon_v1_destroy(win->current_icon);
    wl_shm_destroy_buffer(win->icon_buffer);
    if (win->icon_mgr) xdg_toplevel_icon_manager_v1_destroy(win->icon_mgr);
#endif

    destroy_role(win);
    if (win->fractional_scale) wp_fractional_scale_v1_destroy(win->fractional_scale);
    if (win->viewport) wp_viewport_destroy(win->viewport);
    if (win->surface) wl_surface_destroy(win->surface);
    if (win->cursor_surface) wl_surface_destroy(win->cursor_surface);
    if (win->cursor_theme) wl_cursor_theme_destroy(win->cursor_theme);

    xkb_compose_state_unref(win->xkb_compose_st);
    xkb_compose_table_unref(win->xkb_compose_tbl);
    xkb_state_unref(win->xkb_st);
    xkb_keymap_unref(win->xkb_km);
    xkb_context_unref(win->xkb_ctx);

    for (const WlOutputInfo& o : win->outputs) release_output(o.output);

    if (win->text_input_mgr) zwp_text_input_manager_v3_destroy(win->text_input_mgr);
    if (win->activation_mgr) xdg_activation_v1_destroy(win->activation_mgr);
    if (win->decoration_mgr) zxdg_decoration_manager_v1_destroy(win->decoration_mgr);
    if (win->cursor_shape_mgr) wp_cursor_shape_manager_v1_destroy(win->cursor_shape_mgr);
    if (win->fractional_scale_mgr) wp_fractional_scale_manager_v1_destroy(win->fractional_scale_mgr);
    if (win->viewporter) wp_viewporter_destroy(win->viewporter);
    if (win->xdg_wm_base_obj) xdg_wm_base_destroy(win->xdg_wm_base_obj);
    if (win->data_device_manager) wl_data_device_manager_destroy(win->data_device_manager);
    if (win->shm) wl_shm_destroy(win->shm);
    if (win->subcompositor) wl_subcompositor_destroy(win->subcompositor);
    if (win->compositor) wl_compositor_destroy(win->compositor);
    if (win->registry) wl_registry_destroy(win->registry);
    if (win->display) wl_display_disconnect(win->display);
    if (win->wake_fd >= 0) close(win->wake_fd);

    --g_wl_state.live_windows;
    delete win;
}

DCOMP_API void dcomp_window_show(DcompWindow* win, int32_t visible) {
    if (!win) return;
    if (!visible) {
        if (win->minimized) win->pending_minimize_after_map = true;
        win->minimized = false;
        win->pending_activation_token.clear();
        destroy_activation_tokens(win);
        if (win->mapped) {
            wl_surface_attach(win->surface, nullptr, 0, 0);
            wl_surface_commit(win->surface);
            wl_egl_cancel_frame_callback(win);
            destroy_role(win);
            win->mapped = false;
            win->configured = false;
            win->press_serial = 0;
        }
    } else if (!win->toplevel) {
        // The host presents once dcomp_window_is_configured() reports the resulting configure.
        create_role(win);
    }
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_callbacks(DcompWindow* win, DcompEventCallback on_event, void* user_data) {
    if (!win) return;
    win->on_event = on_event;
    win->user_data = user_data;
}

// ---- Event Loop & Cross-Thread Wakeup ----

static void drain_wake_fd(DcompWindow* win) {
    uint64_t val = 0;
    const ssize_t r = read(win->wake_fd, &val, sizeof(val));
    (void)r;
    // After the read: clearing first could swallow a wake written in between and leave the flag set forever.
    win->wake_pending.exchange(false, std::memory_order_acq_rel);
}

static void pump_key_repeat(DcompWindow* win) {
    if (win->repeat_key == 0) return;
    const uint64_t now = wl_now_ms();
    if (now < win->next_repeat_ms) return;
    emit_xkb_key(win, win->repeat_key, true, now);
    win->next_repeat_ms = now + std::max<uint64_t>(10ull, 1000ull / static_cast<uint64_t>(win->repeat_rate));
}

DCOMP_API DcompResult dcomp_window_poll_events(DcompWindow* win, int32_t* out_quit) {
    if (out_quit) *out_quit = 0;
    return dcomp_window_wait_events(win, 0, 0, nullptr);
}

DCOMP_API DcompResult dcomp_window_wait_events(
    DcompWindow* win,
    uint32_t timeout_ms,
    int32_t wait_for_frame_latency,
    int32_t* out_frame_ready
) {
    if (!win || !win->display) return DCOMP_ERR_INVALID_ARG;
    if (out_frame_ready) *out_frame_ready = 0;
    auto frame_slot_ready = [&] {
        if (!wait_for_frame_latency || !win->frame_ready) return false;
        if (out_frame_ready) *out_frame_ready = 1;
        return true;
    };
    if (frame_slot_ready()) return DCOMP_OK;

    int timeout = static_cast<int>(std::min<uint32_t>(timeout_ms, 60000u));
    while (wl_display_prepare_read(win->display) != 0) {
        if (wl_display_dispatch_pending(win->display) < 0) return DCOMP_ERR_DISCONNECTED;
        if (frame_slot_ready()) return DCOMP_OK;
        timeout = 0; // the host has to react to what was just dispatched before it may sleep
    }
    if (win->repeat_key != 0) {
        const uint64_t now = wl_now_ms();
        const uint64_t rem = (win->next_repeat_ms > now) ? win->next_repeat_ms - now : 0;
        timeout = static_cast<int>(std::min<uint64_t>(static_cast<uint64_t>(timeout), rem));
    }
    const int portal_timeout = wl_portal_timeout_ms(win);
    if (portal_timeout >= 0) timeout = std::min(timeout, portal_timeout);

    const bool output_blocked = wl_display_flush(win->display) < 0 && errno == EAGAIN;

    constexpr size_t kMaxPolledWrites = 8; // further transfers wait until an earlier one finishes
    constexpr size_t kFirstWrite = 3;
    const size_t polled_writes = std::min(win->clipboard_writes.size(), kMaxPolledWrites);
    pollfd pfds[kFirstWrite + kMaxPolledWrites];
    pfds[0] = {wl_display_get_fd(win->display), static_cast<short>(POLLIN | (output_blocked ? POLLOUT : 0)), 0};
    pfds[1] = {win->wake_fd, POLLIN, 0};
    short portal_events = 0;
    const int portal_fd = wl_portal_get_fd(win, portal_events);
    pfds[2] = {portal_fd, portal_events, 0}; // poll() ignores negative fds
    for (size_t i = 0; i < polled_writes; ++i) {
        pfds[kFirstWrite + i] = {win->clipboard_writes[i].fd, POLLOUT, 0};
    }

    const int pr = poll(pfds, kFirstWrite + polled_writes, timeout);
    if (pr < 0) {
        for (pollfd& p : pfds) p.revents = 0;
    }
    if (pfds[0].revents & (POLLIN | POLLERR | POLLHUP)) {
        wl_display_read_events(win->display);
    } else {
        wl_display_cancel_read(win->display);
    }
    if (pfds[1].revents & POLLIN) drain_wake_fd(win);
    if (pfds[2].revents || wl_portal_timeout_ms(win) == 0) wl_portal_dispatch(win);
    for (size_t i = polled_writes; i-- > 0;) {
        if (pfds[kFirstWrite + i].revents && advance_clipboard_write(win->clipboard_writes[i])) {
            close(win->clipboard_writes[i].fd);
            win->clipboard_writes.erase(win->clipboard_writes.begin() + static_cast<ptrdiff_t>(i));
        }
    }

    if (wl_display_dispatch_pending(win->display) < 0) return DCOMP_ERR_DISCONNECTED;

    pump_key_repeat(win);
    frame_slot_ready();
    return DCOMP_OK;
}

DCOMP_API void dcomp_window_wake(DcompWindow* win) {
    if (!win) return;
    if (!win->wake_pending.exchange(true, std::memory_order_acq_rel)) {
        const uint64_t one = 1;
        const ssize_t r = write(win->wake_fd, &one, sizeof(one));
        (void)r;
    }
}

// ---- Window State, Cursors, Placement, Clipboard ----

DCOMP_API void dcomp_window_set_title(DcompWindow* win, const uint16_t* title_utf16) {
    if (!win) return;
    win->title_utf8 = title_utf16 ? wire_string(title_utf16) : "";
    if (win->toplevel) xdg_toplevel_set_title(win->toplevel, win->title_utf8.c_str());
    if (win->display) wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_app_id(DcompWindow* win, const uint16_t* app_id_utf16) {
    if (!win) return;
    std::string id = app_id_utf16 ? wire_string(app_id_utf16) : "";
    if (id.empty()) id = "dev.composedcomp";
    win->app_id_utf8 = id;
    if (win->toplevel) xdg_toplevel_set_app_id(win->toplevel, win->app_id_utf8.c_str());
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_cursor(DcompWindow* win, int32_t cursor_id) {
    if (!win || win->cursor_id == cursor_id) return;
    win->cursor_id = cursor_id;
    update_cursor(win);
    if (win->display) wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_placement_mode(DcompWindow* win, int32_t mode) {
    if (!win) return;
    if (mode == DCOMP_PLACEMENT_MINIMIZED) {
        // Advisory and never confirmed by the compositor, so no STATE_CHANGED is emitted for it.
        if (win->mapped) {
            win->minimized = true;
            xdg_toplevel_set_minimized(win->toplevel);
        } else {
            // Compositors only track, and can only reactivate, a toplevel that has been mapped.
            win->pending_minimize_after_map = true;
        }
    } else {
        const bool was_minimized = win->minimized || win->pending_minimize_after_map;
        win->pending_minimize_after_map = false;
        win->minimized = false;
        win->desired_mode = mode;
        if (win->toplevel) request_desired_mode(win);
        if (was_minimized && confirmed_mode(win) == mode) emit_state_changed(win, mode);
    }
    wl_display_flush(win->display);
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
    if (!win) return;
    win->min_width_px = min_w_px;
    win->min_height_px = min_h_px;
    // max < min is a fatal protocol error
    win->max_width_px = (max_w_px == 0) ? 0 : std::max(max_w_px, min_w_px);
    win->max_height_px = (max_h_px == 0) ? 0 : std::max(max_h_px, min_h_px);
    apply_size_limits(win);
    if (is_normal_mode(win) && !win->changing_scale && clamp_normal_size(win)) {
        if (!win->resizable) apply_size_limits(win);
        apply_window_geometry(win);
        if (update_metrics(win)) emit_resized(win);
    }
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_dark_titlebar(DcompWindow* win, int32_t enabled) {
    // Compositor controls SSD theme via XDG desktop portal color-scheme preference.
    (void)win;
    (void)enabled;
}

DCOMP_API DcompResult dcomp_window_set_icon_bgra(
    DcompWindow* win,
    int32_t icon_size,
    const uint8_t* bgra_pixels,
    uint32_t width,
    uint32_t height
) {
    if (!win || !bgra_pixels || width == 0 || height == 0 ||
        width > kWlMaxIconDimension || height > kWlMaxIconDimension ||
        icon_size < DCOMP_ICON_SIZE_BOTH || icon_size > DCOMP_ICON_SIZE_BIG) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (icon_size == DCOMP_ICON_SIZE_SMALL) return DCOMP_OK; // a toplevel has one icon, the big one
#if DCOMP_HAS_XDG_TOPLEVEL_ICON
    if (win->icon_mgr && win->shm) {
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
            if (win->toplevel) xdg_toplevel_icon_manager_v1_set_icon(win->icon_mgr, win->toplevel, win->current_icon);
            wl_display_flush(win->display);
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
    out_placement->width = static_cast<int32_t>(to_px(win, win->normal_logical_w));
    out_placement->height = static_cast<int32_t>(to_px(win, win->normal_logical_h));
    out_placement->mode = win->minimized ? static_cast<int32_t>(DCOMP_PLACEMENT_MINIMIZED)
        : win->toplevel ? confirmed_mode(win)
        : win->desired_mode;
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_set_placement(DcompWindow* win, const DcompWindowPlacement* placement) {
    if (!win || !placement || placement->struct_size < sizeof(DcompWindowPlacement) ||
        placement->width <= 0 || placement->height <= 0) {
        return DCOMP_ERR_INVALID_ARG;
    }
    dcomp_window_set_bounds_px(
        win, 0, 0, static_cast<uint32_t>(placement->width), static_cast<uint32_t>(placement->height)
    );
    dcomp_window_set_placement_mode(win, placement->mode);
    return DCOMP_OK;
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

    win->initial_w = win->scale_known ? 0 : width_px;
    win->initial_h = win->scale_known ? 0 : height_px;
    win->initial_in_px = true;
    width_px = clamp_px(width_px, win->min_width_px, win->max_width_px);
    height_px = clamp_px(height_px, win->min_height_px, win->max_height_px);
    set_normal_size(win, to_logical(win, width_px), to_logical(win, height_px));
    if (!win->resizable) apply_size_limits(win);
    if (!is_normal_mode(win)) {
        // The compositor dictates the current size; ours applies when it returns to normal.
        win->normal_size_requested = true;
        return DCOMP_OK;
    }
    apply_window_geometry(win);
    if (update_metrics(win)) emit_resized(win);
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

static bool selection_has_text(const DcompWindow* win) {
    const auto it = win->offer_mimes.find(win->selection_offer);
    return it != win->offer_mimes.end() && !it->second.empty();
}

// Transfers the current selection; blocks for at most one second if its owner is unresponsive.
static bool fetch_selection(DcompWindow* win) {
    int fds[2]{-1, -1};
    if (pipe2(fds, O_CLOEXEC | O_NONBLOCK) != 0) return false;
    wl_data_offer_receive(win->selection_offer, win->offer_mimes[win->selection_offer].c_str(), fds[1]);
    close(fds[1]);
    wl_display_flush(win->display);

    std::string utf8;
    char buf[8192];
    bool complete = false;
    const uint64_t deadline = wl_now_ms() + 1000ull;
    while (true) {
        const ssize_t n = read(fds[0], buf, sizeof(buf));
        if (n > 0) {
            utf8.append(buf, static_cast<size_t>(n));
        } else if (n == 0) {
            complete = true;
            break;
        } else if (errno != EAGAIN && errno != EINTR) {
            break;
        }
        const uint64_t now = wl_now_ms();
        if (now >= deadline) break;
        pollfd pfd{fds[0], POLLIN, 0};
        poll(&pfd, 1, static_cast<int>(deadline - now));
    }
    close(fds[0]);
    if (!complete) return false;
    win->selection_utf16 = wl_utf8_to_utf16(utf8);
    win->selection_fetched = true;
    return true;
}

DCOMP_API int32_t dcomp_clipboard_has_text(DcompWindow* win) {
    if (!win) return 0;
    if (owns_selection(win)) return win->owned_clipboard_utf8->empty() ? 0 : 1;
    return selection_has_text(win) ? 1 : 0;
}

DCOMP_API DcompResult dcomp_clipboard_get_text(
    DcompWindow* win,
    uint16_t* out_utf16,
    uint32_t cap_chars,
    uint32_t* out_len_chars
) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    if (out_len_chars) *out_len_chars = 0;

    std::vector<uint16_t> own;
    const bool is_own = owns_selection(win);
    if (is_own) {
        // Reading our own selection through the pipe would deadlock: we are also the writer.
        own = wl_utf8_to_utf16(*win->owned_clipboard_utf8);
    } else {
        if (!selection_has_text(win)) return DCOMP_ERR_NOT_FOUND;
        if (!win->selection_fetched && !fetch_selection(win)) return DCOMP_ERR_WIN32;
    }
    const std::vector<uint16_t>& u16 = is_own ? own : win->selection_utf16;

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
    // Compositors may silently ignore a selection without a valid input serial. Claiming ownership anyway
    // would make get_text return our text forever, whatever other clients copy.
    if (!win->data_device || win->last_input_serial == 0) return DCOMP_ERR_WIN32;

    win->owned_clipboard_utf8 = std::make_shared<const std::string>(
        text_utf16 ? wl_utf16_to_utf8(text_utf16, static_cast<int32_t>(len_chars)) : std::string()
    );
    wl_data_source* src = wl_data_device_manager_create_data_source(win->data_device_manager);
    wl_data_source_add_listener(src, &kDataSourceListener, win);
    wl_data_source_offer(src, "text/plain;charset=utf-8");
    wl_data_source_offer(src, "UTF8_STRING");
    wl_data_source_offer(src, "text/plain");
    if (win->owned_mime.empty()) {
        win->owned_mime =
            "application/x-compose-dcomp." + std::to_string(getpid()) + "." + std::to_string(wl_now_ms());
    }
    wl_data_source_offer(src, win->owned_mime.c_str());
    wl_data_device_set_selection(win->data_device, src, win->last_input_serial);
    win->selection_is_own = true;
    if (win->owned_selection_source) wl_data_source_destroy(win->owned_selection_source);
    win->owned_selection_source = src;
    wl_display_flush(win->display);
    return DCOMP_OK;
}

DCOMP_API uint64_t dcomp_window_get_hwnd(DcompWindow* win) {
    if (!win || !win->surface) return 0;
    return ptr_to_u64(win->surface);
}

static void activation_token_done(void* data, xdg_activation_token_v1* token, const char* token_str) {
    auto* win = static_cast<DcompWindow*>(data);
    if (win) {
        auto& vec = win->pending_activation_tokens;
        vec.erase(std::remove(vec.begin(), vec.end(), token), vec.end());
        if (win->activation_mgr && win->surface && token_str && *token_str) {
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
    if (!win) return 0;
    win->pending_minimize_after_map = false;
    if (!win->activation_mgr) return 0;

    // 1. Explicit activation token forwarded from a second instance or launcher.
    //    If the surface is not yet mapped (e.g. awaiting async remap configure), queue it until first map.
    if (activation_token_utf16) {
        std::string token = wire_string(activation_token_utf16);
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
    return (win && win->configured) ? 1 : 0;
}

DCOMP_API void dcomp_window_set_active_gesture(DcompWindow* win, int32_t is_touch, int32_t id) {
    if (!win) return;
    uint32_t serial = 0;
    if (is_touch) {
        const auto it = win->active_touches.find(id);
        if (it != win->active_touches.end()) serial = it->second.serial;
    } else if (id >= 0 && id <= DCOMP_MOUSE_BUTTON_FORWARD) {
        serial = win->button_serials[id];
    }
    if (serial == 0) return; // released while the host handled the press
    win->press_serial = serial;
    win->press_is_touch = is_touch != 0;
    win->press_id = id;
}

// The compositor takes over the pointer from here on, so the release will not be delivered to us.
static uint32_t take_press_serial(DcompWindow* win) {
    if (!win->toplevel) return 0; // hidden; a press sent before the unmap can still arrive
    const uint32_t serial = win->press_serial;
    win->press_serial = 0;
    if (serial != 0 && !win->press_is_touch) release_all_buttons(win);
    return serial;
}

DCOMP_API void dcomp_window_begin_move(DcompWindow* win) {
    if (!win || win->fullscreen) return;
    const uint32_t serial = take_press_serial(win);
    if (serial == 0) return;
    xdg_toplevel_move(win->toplevel, win->seat, serial);
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_begin_resize(DcompWindow* win, int32_t edge) {
    if (!win || win->fullscreen || !win->resizable) return;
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
    const uint32_t serial = take_press_serial(win);
    if (serial == 0) return;
    xdg_toplevel_resize(win->toplevel, win->seat, serial, static_cast<uint32_t>(edge));
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_show_window_menu(DcompWindow* win, int32_t x_px, int32_t y_px) {
    if (!win) return;
    const uint32_t serial = take_press_serial(win);
    if (serial == 0) return;
    const int32_t lx = static_cast<int32_t>(std::lround(x_px / win->dpi_scale));
    const int32_t ly = static_cast<int32_t>(std::lround(y_px / win->dpi_scale));
    xdg_toplevel_show_window_menu(win->toplevel, win->seat, serial, lx, ly);
    wl_display_flush(win->display);
}

DCOMP_API void dcomp_window_set_ime_callback(DcompWindow* win, DcompImeCallback on_ime, void* user_data) {
    if (!win) return;
    win->on_ime = on_ime;
    win->ime_user_data = user_data;
}

DCOMP_API void dcomp_window_set_ime_state(DcompWindow* win, const DcompImeState* state) {
    if (!win || !state || state->struct_size < sizeof(DcompImeState)) return;
    WlTextInputSink sink(win);
    win->ime.on_set_state(sink, *state, win->dpi_scale);
}

DCOMP_API void dcomp_window_reset_ime(DcompWindow* win, uint64_t session_id) {
    if (!win) return;
    WlTextInputSink sink(win);
    win->ime.on_reset(sink, session_id, win->dpi_scale);
}
