#include "wl_host_internal.h"

#include <dbus/dbus.h>
#include <poll.h>

#include <algorithm>
#include <charconv>
#include <cmath>
#include <cstring>
#include <new>
#include <vector>

namespace {

constexpr uint32_t kDefaultLinuxDoubleClickMs = 400u;
constexpr uint32_t kDefaultLinuxDragThresholdDp = 8u;
constexpr uint64_t kColorReadRetryDelayMs = 2000u;

// UI thread only. Kept across sequential windows as the best initial value for the next one.
int32_t g_cached_theme = DCOMP_SYSTEM_THEME_UNKNOWN;
uint32_t g_cached_double_click_ms = kDefaultLinuxDoubleClickMs;
uint32_t g_cached_drag_threshold_dp = kDefaultLinuxDragThresholdDp;

enum class PortalQueryKind {
    ColorScheme,
    GnomeDoubleClick,
    KdeDoubleClick,
    GnomeDragThreshold,
};

struct WlPortalPending {
    WlPortalMonitor* monitor{nullptr};
    DBusPendingCall* call{nullptr};
    PortalQueryKind kind{PortalQueryKind::ColorScheme};
};

bool extract_int_from_variant_iter(DBusMessageIter* iter, int64_t& out_val) {
    DBusMessageIter cur = *iter;
    for (int depth = 0; depth < 4; ++depth) {
        const int type = dbus_message_iter_get_arg_type(&cur);
        if (type == DBUS_TYPE_VARIANT) {
            DBusMessageIter sub{};
            dbus_message_iter_recurse(&cur, &sub);
            cur = sub;
        } else if (type == DBUS_TYPE_UINT32) {
            dbus_uint32_t v = 0;
            dbus_message_iter_get_basic(&cur, &v);
            out_val = static_cast<int64_t>(v);
            return true;
        } else if (type == DBUS_TYPE_INT32) {
            dbus_int32_t v = 0;
            dbus_message_iter_get_basic(&cur, &v);
            out_val = static_cast<int64_t>(v);
            return true;
        } else if (type == DBUS_TYPE_STRING) {
            const char* s = nullptr;
            dbus_message_iter_get_basic(&cur, &s);
            // Not strtol: glibc >= 2.38 headers bind it to a symbol older distributions lack.
            return std::from_chars(s, s + std::strlen(s), out_val).ec == std::errc();
        } else {
            return false;
        }
    }
    return false;
}

int32_t map_portal_color_scheme(int64_t val) {
    if (val == 1) return DCOMP_SYSTEM_THEME_DARK;
    if (val == 2) return DCOMP_SYSTEM_THEME_LIGHT;
    return DCOMP_SYSTEM_THEME_UNKNOWN;
}

uint32_t clamp_double_click_ms(int64_t val) {
    if (val < 100 || val > 2000) return kDefaultLinuxDoubleClickMs;
    return static_cast<uint32_t>(val);
}

uint32_t clamp_drag_threshold_dp(int64_t val) {
    if (val < 2 || val > 64) return kDefaultLinuxDragThresholdDp;
    return static_cast<uint32_t>(val);
}

} // namespace

struct WlPortalTimeout {
    DBusTimeout* timeout{nullptr};
    uint64_t due_ms{0};
};

struct WlPortalMonitor {
    DBusConnection* conn{nullptr};
    int fd{-1};
    bool dirty_notify{false};
    // One colour-scheme read at a time: a change while it is in flight marks it stale, and its reply is dropped for a
    // new read. So a burst of changes costs two reads, and an older answer never lands after a newer one.
    bool color_read_in_flight{false};
    bool color_read_stale{false};
    bool color_read_is_retry{false};
    uint64_t color_retry_due_ms{0}; // 0 = none
    std::vector<WlPortalPending*> pending_calls;
    // Reply deadlines, run by the window's wait loop: libdbus fires none on its own.
    std::vector<WlPortalTimeout> timeouts;
};

static void arm_portal_timeout(WlPortalTimeout& t) {
    t.due_ms = wl_now_ms() + static_cast<uint64_t>(std::max(0, dbus_timeout_get_interval(t.timeout)));
}

static dbus_bool_t portal_add_timeout(DBusTimeout* timeout, void* data) {
    WlPortalTimeout t{timeout, 0};
    arm_portal_timeout(t);
    static_cast<WlPortalMonitor*>(data)->timeouts.push_back(t);
    return TRUE;
}

static void portal_remove_timeout(DBusTimeout* timeout, void* data) {
    std::erase_if(static_cast<WlPortalMonitor*>(data)->timeouts, [timeout](const WlPortalTimeout& t) {
        return t.timeout == timeout;
    });
}

static void portal_toggle_timeout(DBusTimeout* timeout, void* data) {
    for (WlPortalTimeout& t : static_cast<WlPortalMonitor*>(data)->timeouts) {
        if (t.timeout == timeout) arm_portal_timeout(t);
    }
}

static void request_color_scheme(WlPortalMonitor* mon);

template <typename T>
static void update_cached(WlPortalMonitor* mon, T& cached, T next) {
    if (cached == next) return;
    cached = next;
    mon->dirty_notify = true;
}

static void apply_portal_setting(WlPortalMonitor* mon, PortalQueryKind kind, int64_t val) {
    switch (kind) {
        case PortalQueryKind::ColorScheme:
            update_cached(mon, g_cached_theme, map_portal_color_scheme(val));
            break;
        case PortalQueryKind::GnomeDoubleClick:
        case PortalQueryKind::KdeDoubleClick:
            update_cached(mon, g_cached_double_click_ms, clamp_double_click_ms(val));
            break;
        case PortalQueryKind::GnomeDragThreshold:
            update_cached(mon, g_cached_drag_threshold_dp, clamp_drag_threshold_dp(val));
            break;
    }
}

static void portal_pending_notify(DBusPendingCall* pending, void* user_data) {
    auto* req = static_cast<WlPortalPending*>(user_data);
    WlPortalMonitor* mon = req->monitor;

    const bool color = req->kind == PortalQueryKind::ColorScheme;
    const bool stale = color && mon->color_read_stale;
    if (color) {
        mon->color_read_in_flight = false;
        mon->color_read_stale = false;
    }

    DBusMessage* reply = dbus_pending_call_steal_reply(pending);
    if (reply) {
        if (stale) {
            // Superseded: read again below.
        } else if (dbus_message_get_type(reply) == DBUS_MESSAGE_TYPE_METHOD_RETURN) {
            DBusMessageIter iter{};
            int64_t val = 0;
            if (dbus_message_iter_init(reply, &iter) && extract_int_from_variant_iter(&iter, val)) {
                apply_portal_setting(mon, req->kind, val);
            }
        } else if (color && !mon->color_read_is_retry && dbus_message_is_error(reply, DBUS_ERROR_NO_REPLY)) {
            // The deadline passed or the portal left the bus. That says nothing about the scheme, and the portal may
            // never signal again, so read once more. Any other error is the portal's answer and would not change.
            mon->color_retry_due_ms = wl_now_ms() + kColorReadRetryDelayMs;
        }
        dbus_message_unref(reply);
    }

    std::erase(mon->pending_calls, req);
    dbus_pending_call_unref(pending);
    delete req;
    if (stale) request_color_scheme(mon);
}

static DBusHandlerResult portal_message_filter(DBusConnection*, DBusMessage* msg, void* user_data) {
    auto* mon = static_cast<WlPortalMonitor*>(user_data);
    if (dbus_message_is_signal(msg, "org.freedesktop.portal.Settings", "SettingChanged")) {
        DBusMessageIter iter{};
        if (dbus_message_iter_init(msg, &iter) &&
            dbus_message_iter_get_arg_type(&iter) == DBUS_TYPE_STRING) {
            const char* ns = nullptr;
            dbus_message_iter_get_basic(&iter, &ns);
            if (dbus_message_iter_next(&iter) &&
                dbus_message_iter_get_arg_type(&iter) == DBUS_TYPE_STRING) {
                const char* key = nullptr;
                dbus_message_iter_get_basic(&iter, &key);
                if (ns && key && dbus_message_iter_next(&iter)) {
                    int64_t val = 0;
                    if (std::strcmp(ns, "org.freedesktop.appearance") == 0 && std::strcmp(key, "color-scheme") == 0) {
                        // The signal carries one backend's value. With several (Plasma's Settings=kde;gtk) a switch to
                        // light can end with gtk's 0 after KDE's 2; a read answers in the backends' preference order.
                        request_color_scheme(mon);
                    } else if (extract_int_from_variant_iter(&iter, val)) {
                        if (std::strcmp(ns, "org.gnome.desktop.peripherals.mouse") == 0 &&
                            std::strcmp(key, "double-click") == 0) {
                            apply_portal_setting(mon, PortalQueryKind::GnomeDoubleClick, val);
                        } else if (std::strcmp(ns, "org.kde.kdeglobals.KDE") == 0 &&
                                   std::strcmp(key, "DoubleClickInterval") == 0) {
                            apply_portal_setting(mon, PortalQueryKind::KdeDoubleClick, val);
                        } else if (std::strcmp(ns, "org.gnome.desktop.peripherals.mouse") == 0 &&
                                   std::strcmp(key, "drag-threshold") == 0) {
                            apply_portal_setting(mon, PortalQueryKind::GnomeDragThreshold, val);
                        }
                    }
                }
            }
        }
        return DBUS_HANDLER_RESULT_HANDLED;
    }
    return DBUS_HANDLER_RESULT_NOT_YET_HANDLED;
}

// Only queues: libdbus writes what the socket takes, and the wait loop's POLLOUT sends the rest.
static bool send_async_portal_read(WlPortalMonitor* mon, const char* ns, const char* key, PortalQueryKind kind) {
    DBusMessage* msg = dbus_message_new_method_call(
        "org.freedesktop.portal.Desktop",
        "/org/freedesktop/portal/desktop",
        "org.freedesktop.portal.Settings",
        "Read" // not ReadOne: that needs interface version 2. Read's extra variant layer is unwrapped on reply.
    );
    if (!msg) return false;
    dbus_message_append_args(msg, DBUS_TYPE_STRING, &ns, DBUS_TYPE_STRING, &key, DBUS_TYPE_INVALID);

    DBusPendingCall* pending = nullptr;
    if (!dbus_connection_send_with_reply(mon->conn, msg, &pending, DBUS_TIMEOUT_USE_DEFAULT) || !pending) {
        dbus_message_unref(msg);
        return false;
    }
    dbus_message_unref(msg);

    auto* req = new (std::nothrow) WlPortalPending{mon, pending, kind};
    if (!req) {
        dbus_pending_call_cancel(pending);
        dbus_pending_call_unref(pending);
        return false;
    }
    if (!dbus_pending_call_set_notify(pending, portal_pending_notify, req, nullptr)) {
        dbus_pending_call_cancel(pending);
        dbus_pending_call_unref(pending);
        delete req;
        return false;
    }
    mon->pending_calls.push_back(req);
    return true;
}

static void send_color_read(WlPortalMonitor* mon, bool retry) {
    mon->color_retry_due_ms = 0;
    mon->color_read_is_retry = retry;
    mon->color_read_in_flight =
        send_async_portal_read(mon, "org.freedesktop.appearance", "color-scheme", PortalQueryKind::ColorScheme);
}

static void request_color_scheme(WlPortalMonitor* mon) {
    if (mon->color_read_in_flight) {
        mon->color_read_stale = true;
    } else {
        send_color_read(mon, false);
    }
}

void wl_portal_init(DcompWindow* win) {
    if (!win || win->portal) return;

    DBusError err;
    dbus_error_init(&err);
    DBusConnection* conn = dbus_bus_get_private(DBUS_BUS_SESSION, &err);
    if (dbus_error_is_set(&err) || !conn) {
        dbus_error_free(&err);
        if (conn) {
            dbus_connection_close(conn);
            dbus_connection_unref(conn);
        }
        return;
    }
    dbus_error_free(&err);
    dbus_connection_set_exit_on_disconnect(conn, FALSE);

    auto* mon = new (std::nothrow) WlPortalMonitor();
    if (!mon) {
        dbus_connection_close(conn);
        dbus_connection_unref(conn);
        return;
    }
    mon->conn = conn;

    if (!dbus_connection_add_filter(conn, portal_message_filter, mon, nullptr) ||
        !dbus_connection_set_timeout_functions(
            conn, portal_add_timeout, portal_remove_timeout, portal_toggle_timeout, mon, nullptr
        )) {
        dbus_connection_close(conn);
        dbus_connection_unref(conn);
        delete mon;
        return;
    }

    // Subscribe BEFORE issuing asynchronous initial reads so no SettingChanged signal can be missed.
    // Passing nullptr for DBusError sends AddMatch asynchronously without blocking startup.
    dbus_bus_add_match(
        conn,
        "type='signal',interface='org.freedesktop.portal.Settings',member='SettingChanged'",
        nullptr
    );

    request_color_scheme(mon);
    send_async_portal_read(mon, "org.gnome.desktop.peripherals.mouse", "double-click", PortalQueryKind::GnomeDoubleClick);
    send_async_portal_read(mon, "org.kde.kdeglobals.KDE", "DoubleClickInterval", PortalQueryKind::KdeDoubleClick);
    send_async_portal_read(mon, "org.gnome.desktop.peripherals.mouse", "drag-threshold", PortalQueryKind::GnomeDragThreshold);

    win->portal = mon;
    int unix_fd = -1;
    if (!dbus_connection_get_unix_fd(conn, &unix_fd) || unix_fd < 0) {
        wl_portal_destroy(win);
        return;
    }
    mon->fd = unix_fd;
}

void wl_portal_destroy(DcompWindow* win) {
    if (!win->portal) return;
    WlPortalMonitor* mon = win->portal;
    win->portal = nullptr;

    for (WlPortalPending* req : mon->pending_calls) {
        dbus_pending_call_cancel(req->call);
        dbus_pending_call_unref(req->call);
        delete req;
    }
    dbus_connection_remove_filter(mon->conn, portal_message_filter, mon);
    dbus_connection_set_timeout_functions(mon->conn, nullptr, nullptr, nullptr, nullptr, nullptr);
    dbus_connection_close(mon->conn);
    dbus_connection_unref(mon->conn);
    delete mon;
}

int wl_portal_get_fd(DcompWindow* win, short& out_events) {
    if (!win->portal) return -1;
    out_events = static_cast<short>(
        POLLIN | (dbus_connection_has_messages_to_send(win->portal->conn) ? POLLOUT : 0)
    );
    return win->portal->fd;
}

int wl_portal_timeout_ms(DcompWindow* win) {
    if (!win->portal) return -1;
    uint64_t due = win->portal->color_retry_due_ms != 0 ? win->portal->color_retry_due_ms : UINT64_MAX;
    for (const WlPortalTimeout& t : win->portal->timeouts) {
        if (dbus_timeout_get_enabled(t.timeout)) due = std::min(due, t.due_ms);
    }
    if (due == UINT64_MAX) return -1;
    const uint64_t now = wl_now_ms();
    return due > now ? static_cast<int>(std::min<uint64_t>(due - now, 60000u)) : 0;
}

// Makes libdbus answer overdue calls with NoReply; the next dispatch delivers it.
static void run_due_timeouts(WlPortalMonitor* mon) {
    const uint64_t now = wl_now_ms();
    std::vector<DBusTimeout*> due;
    for (const WlPortalTimeout& t : mon->timeouts) {
        if (dbus_timeout_get_enabled(t.timeout) && t.due_ms <= now) due.push_back(t.timeout);
    }
    for (DBusTimeout* timeout : due) {
        // Handling an earlier one may have removed this one.
        const auto it = std::find_if(mon->timeouts.begin(), mon->timeouts.end(), [timeout](const WlPortalTimeout& t) {
            return t.timeout == timeout;
        });
        if (it == mon->timeouts.end()) continue;
        arm_portal_timeout(*it);
        dbus_timeout_handle(timeout);
    }
}

void wl_portal_dispatch(DcompWindow* win) {
    WlPortalMonitor* mon = win->portal;
    mon->dirty_notify = false;

    // Never dbus_connection_flush: it blocks the window's thread for as long as the bus does not read.
    dbus_connection_read_write(mon->conn, 0);
    run_due_timeouts(mon);
    while (dbus_connection_dispatch(mon->conn) == DBUS_DISPATCH_DATA_REMAINS) {}

    const bool should_notify = mon->dirty_notify;
    if (!dbus_connection_get_is_connected(mon->conn)) {
        wl_portal_destroy(win);
    } else if (mon->color_retry_due_ms != 0 && mon->color_retry_due_ms <= wl_now_ms()) {
        send_color_read(mon, true);
    }

    if (should_notify) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_THEME_CHANGED;
        ev.i0 = g_cached_theme;
        ev.i1 = g_cached_theme;
        wl_emit_event(win, ev);
    }
}

DCOMP_API int32_t dcomp_get_system_theme(void) {
    return g_cached_theme;
}

// The portal has one colour preference for the whole desktop.
DCOMP_API int32_t dcomp_get_shell_theme(void) {
    return g_cached_theme;
}

DCOMP_API uint32_t dcomp_get_double_click_time_ms(void) {
    return g_cached_double_click_ms;
}

DCOMP_API void dcomp_window_get_double_click_size_px(DcompWindow* win, uint32_t* out_w_px, uint32_t* out_h_px) {
    const float scale = (win && win->dpi_scale > 0.0f) ? win->dpi_scale : 1.0f;
    const uint32_t dp = g_cached_drag_threshold_dp;
    const uint32_t px = std::max<uint32_t>(4u, static_cast<uint32_t>(std::lround(dp * scale)));
    if (out_w_px) *out_w_px = px;
    if (out_h_px) *out_h_px = px;
}
