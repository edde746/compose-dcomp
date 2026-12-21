#include "wl_host_internal.h"

#include <dbus/dbus.h>
#include <poll.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace {

constexpr uint32_t kDefaultLinuxDoubleClickMs = 400u;
constexpr uint32_t kDefaultLinuxDragThresholdDp = 8u;
// A colour read that got no reply (NoReply: its deadline passed, or the portal left the bus without answering) is
// sent again once, this long after.
constexpr uint64_t kColorReadRetryDelayMs = 2000u;

std::atomic<int32_t> g_cached_theme{DCOMP_SYSTEM_THEME_UNKNOWN};
std::atomic<uint32_t> g_cached_double_click_ms{kDefaultLinuxDoubleClickMs};
std::atomic<uint32_t> g_cached_drag_threshold_dp{kDefaultLinuxDragThresholdDp};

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
            if (s && *s) {
                char* end = nullptr;
                long parsed = std::strtol(s, &end, 10);
                if (end && end != s) {
                    out_val = static_cast<int64_t>(parsed);
                    return true;
                }
            }
            return false;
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
    DcompWindow* owner{nullptr};
    DBusConnection* conn{nullptr};
    int fd{-1};
    bool disconnected{false};
    bool dirty_notify{false};
    // One colour-scheme read at a time: a change while it is in flight marks it stale, and its reply is dropped for
    // a new read, so a burst of changes costs two reads and an older answer never lands after a newer one.
    bool color_read_in_flight{false};
    bool color_read_stale{false};
    // The read in flight is the retry of one that got no reply: it isn't retried again.
    bool color_read_is_retry{false};
    // When the retry of a read that got no reply is due (wl_now_ms), or 0 for none. A change clears it: it reads at
    // once instead.
    uint64_t color_retry_due_ms{0};
    // Each read's reply deadline (DBUS_TIMEOUT_USE_DEFAULT, 25 s, unless COMPOSE_DCOMP_PORTAL_REPLY_TIMEOUT_MS says).
    int reply_timeout_ms{DBUS_TIMEOUT_USE_DEFAULT};
    std::vector<WlPortalPending*> pending_calls;
    // The connection's timeouts (reply deadlines), run by the window's wait loop: libdbus fires none on its own.
    std::vector<WlPortalTimeout> timeouts;
};

static void arm_portal_timeout(WlPortalTimeout& t) {
    t.due_ms = wl_now_ms() + static_cast<uint64_t>(std::max(0, dbus_timeout_get_interval(t.timeout)));
}

static dbus_bool_t portal_add_timeout(DBusTimeout* timeout, void* data) {
    auto* mon = static_cast<WlPortalMonitor*>(data);
    WlPortalTimeout t{timeout, 0};
    arm_portal_timeout(t);
    mon->timeouts.push_back(t);
    return TRUE;
}

static void portal_remove_timeout(DBusTimeout* timeout, void* data) {
    auto& v = static_cast<WlPortalMonitor*>(data)->timeouts;
    v.erase(std::remove_if(v.begin(), v.end(), [timeout](const WlPortalTimeout& t) { return t.timeout == timeout; }), v.end());
}

static void portal_toggle_timeout(DBusTimeout* timeout, void* data) {
    for (WlPortalTimeout& t : static_cast<WlPortalMonitor*>(data)->timeouts) {
        if (t.timeout == timeout) arm_portal_timeout(t);
    }
}

static void request_color_scheme(WlPortalMonitor* mon);
static void send_color_read(WlPortalMonitor* mon, bool retry);

static void apply_portal_setting(WlPortalMonitor* mon, PortalQueryKind kind, int64_t val) {
    if (!mon) return;
    switch (kind) {
        case PortalQueryKind::ColorScheme: {
            const int32_t next = map_portal_color_scheme(val);
            if (g_cached_theme.exchange(next, std::memory_order_relaxed) != next) {
                mon->dirty_notify = true;
            }
            break;
        }
        case PortalQueryKind::GnomeDoubleClick:
        case PortalQueryKind::KdeDoubleClick: {
            const uint32_t next = clamp_double_click_ms(val);
            if (g_cached_double_click_ms.exchange(next, std::memory_order_relaxed) != next) {
                mon->dirty_notify = true;
            }
            break;
        }
        case PortalQueryKind::GnomeDragThreshold: {
            const uint32_t next = clamp_drag_threshold_dp(val);
            if (g_cached_drag_threshold_dp.exchange(next, std::memory_order_relaxed) != next) {
                mon->dirty_notify = true;
            }
            break;
        }
    }
}

static void portal_pending_notify(DBusPendingCall* pending, void* user_data) {
    auto* req = static_cast<WlPortalPending*>(user_data);
    if (!req) return;
    WlPortalMonitor* mon = req->monitor;

    DBusMessage* reply = dbus_pending_call_steal_reply(pending);
    const bool color = req->kind == PortalQueryKind::ColorScheme && mon;
    bool stale = false;
    bool was_retry = false;
    if (color) {
        mon->color_read_in_flight = false;
        stale = mon->color_read_stale;
        mon->color_read_stale = false;
        was_retry = mon->color_read_is_retry;
        mon->color_read_is_retry = false;
    }
    if (reply) {
        if (!stale && dbus_message_get_type(reply) == DBUS_MESSAGE_TYPE_METHOD_RETURN) {
            DBusMessageIter iter{};
            int64_t val = 0;
            if (dbus_message_iter_init(reply, &iter) && extract_int_from_variant_iter(&iter, val)) {
                apply_portal_setting(mon, req->kind, val);
            }
        } else if (color && !stale && !was_retry && dbus_message_is_error(reply, DBUS_ERROR_NO_REPLY)) {
            // No answer (the reply's deadline passed, or the portal left the bus without one) says nothing about
            // the scheme, and the portal may not signal again: read once more, after a pause. Any other error is
            // the portal's answer (no such setting, no such method) and asking again won't change it.
            mon->color_retry_due_ms = wl_now_ms() + kColorReadRetryDelayMs;
        }
        dbus_message_unref(reply);
    }

    if (mon) {
        auto& vec = mon->pending_calls;
        vec.erase(std::remove(vec.begin(), vec.end(), req), vec.end());
        // The scheme changed again while this read was out: ask for the value now.
        if (stale) request_color_scheme(mon);
    }
    dbus_pending_call_unref(pending);
    delete req;
}

static bool send_async_portal_read(WlPortalMonitor* mon, const char* ns, const char* key, PortalQueryKind kind);

static void send_color_read(WlPortalMonitor* mon, bool retry) {
    mon->color_read_is_retry = retry;
    mon->color_read_in_flight =
        send_async_portal_read(mon, "org.freedesktop.appearance", "color-scheme", PortalQueryKind::ColorScheme);
}

static void request_color_scheme(WlPortalMonitor* mon) {
    // A change supersedes a retry still waiting for its time: the read it asks for answers both.
    mon->color_retry_due_ms = 0;
    if (mon->color_read_in_flight) {
        mon->color_read_stale = true;
        return;
    }
    send_color_read(mon, false);
}

static DBusHandlerResult portal_message_filter(DBusConnection*, DBusMessage* msg, void* user_data) {
    auto* mon = static_cast<WlPortalMonitor*>(user_data);
    if (!mon || !msg) return DBUS_HANDLER_RESULT_NOT_YET_HANDLED;

    if (dbus_message_is_signal(msg, DBUS_INTERFACE_LOCAL, "Disconnected")) {
        mon->disconnected = true;
        return DBUS_HANDLER_RESULT_HANDLED;
    }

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
                        // xdg-desktop-portal passes on every Settings backend's signal (Plasma's portals.conf:
                        // Settings=kde;gtk), so a switch to light can end with the gtk backend's 0 (GNOME's
                        // "default") after KDE's 2: the signal's value is one backend's, and a read answers in the
                        // backends' preference order.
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

// Sends Settings.Read, which every version of the portal has (version 1, e.g. xdg-desktop-portal 1.14, has no
// ReadOne); its value comes wrapped in one more variant, which extract_int_from_variant_iter unwraps. Queued without
// blocking: libdbus writes what the socket takes, and the wait loop's POLLOUT sends the rest.
static bool send_async_portal_read(WlPortalMonitor* mon, const char* ns, const char* key, PortalQueryKind kind) {
    if (!mon || !mon->conn) return false;
    DBusMessage* msg = dbus_message_new_method_call(
        "org.freedesktop.portal.Desktop",
        "/org/freedesktop/portal/desktop",
        "org.freedesktop.portal.Settings",
        "Read"
    );
    if (!msg) return false;
    dbus_message_append_args(msg, DBUS_TYPE_STRING, &ns, DBUS_TYPE_STRING, &key, DBUS_TYPE_INVALID);

    DBusPendingCall* pending = nullptr;
    if (!dbus_connection_send_with_reply(mon->conn, msg, &pending, mon->reply_timeout_ms) || !pending) {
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

void wl_portal_init(DcompWindow* win) {
    if (!win || win->portal) return;

    // Connecting is synchronous: dbus_bus_get_private connects, authenticates and waits for the bus's Hello reply
    // before it returns. What follows never waits on the bus: the window's event loop only reads and writes what the
    // socket takes at once (wl_portal_dispatch).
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
    mon->owner = win;
    mon->conn = conn;
    // For the harness's portal check (L3-5): a short reply deadline, so a read's expiry is quick to reach.
    if (const char* v = std::getenv("COMPOSE_DCOMP_PORTAL_REPLY_TIMEOUT_MS"); v && *v) {
        const long ms = std::strtol(v, nullptr, 10);
        if (ms > 0) mon->reply_timeout_ms = static_cast<int>(std::min(ms, 600000L));
    }

    if (!dbus_connection_add_filter(conn, portal_message_filter, mon, nullptr)) {
        dbus_connection_close(conn);
        dbus_connection_unref(conn);
        delete mon;
        return;
    }
    if (!dbus_connection_set_timeout_functions(
            conn, portal_add_timeout, portal_remove_timeout, portal_toggle_timeout, mon, nullptr
        )) {
        dbus_connection_remove_filter(conn, portal_message_filter, mon);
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
        wl_portal_retire(win);
        return;
    }
    mon->fd = unix_fd;
}

void wl_portal_retire(DcompWindow* win) {
    if (!win || !win->portal) return;
    WlPortalMonitor* mon = win->portal;
    win->portal = nullptr;

    // Cancel all outstanding async calls before destroying the connection or monitor
    auto calls = std::move(mon->pending_calls);
    mon->pending_calls.clear();
    for (WlPortalPending* req : calls) {
        if (!req) continue;
        req->monitor = nullptr;
        if (req->call) {
            dbus_pending_call_cancel(req->call);
            dbus_pending_call_unref(req->call);
        }
        delete req;
    }

    if (mon->conn) {
        dbus_connection_remove_filter(mon->conn, portal_message_filter, mon);
        dbus_connection_set_timeout_functions(mon->conn, nullptr, nullptr, nullptr, nullptr, nullptr);
        dbus_connection_close(mon->conn);
        dbus_connection_unref(mon->conn);
        mon->conn = nullptr;
    }
    mon->fd = -1;
    delete mon;
}

void wl_portal_destroy(DcompWindow* win) {
    wl_portal_retire(win);
}

int wl_portal_get_fd(DcompWindow* win, short* out_events) {
    if (!win || !win->portal || win->portal->disconnected) return -1;
    WlPortalMonitor* mon = win->portal;
    if (out_events) *out_events = POLLIN | (dbus_connection_has_messages_to_send(mon->conn) ? POLLOUT : 0);
    return mon->fd;
}

int wl_portal_timeout_ms(DcompWindow* win) {
    if (!win || !win->portal) return -1;
    const uint64_t now = wl_now_ms();
    int64_t next = -1;
    auto consider = [&](uint64_t due_ms) {
        const int64_t left = due_ms > now ? static_cast<int64_t>(due_ms - now) : 0;
        if (next < 0 || left < next) next = left;
    };
    for (const WlPortalTimeout& t : win->portal->timeouts) {
        if (dbus_timeout_get_enabled(t.timeout)) consider(t.due_ms);
    }
    if (win->portal->color_retry_due_ms != 0) consider(win->portal->color_retry_due_ms);
    return static_cast<int>(std::min<int64_t>(next, 60000));
}

void wl_portal_dispatch(DcompWindow* win) {
    if (!win || !win->portal || !win->portal->conn) return;
    WlPortalMonitor* mon = win->portal;
    mon->dirty_notify = false;

    // Never blocks: with a zero timeout libdbus reads what has arrived and writes what the socket takes now (its
    // socket is non-blocking); what is left to send waits for the next POLLOUT. A stalled or backpressured bus
    // can't hold the window's thread.
    if (!dbus_connection_read_write(mon->conn, 0)) {
        wl_portal_retire(win);
        return;
    }
    // Due reply deadlines: libdbus answers the pending call with a NoReply error, delivered by the dispatch below.
    const uint64_t now = wl_now_ms();
    std::vector<DBusTimeout*> due;
    for (const WlPortalTimeout& t : mon->timeouts) {
        if (dbus_timeout_get_enabled(t.timeout) && t.due_ms <= now) due.push_back(t.timeout);
    }
    for (DBusTimeout* timeout : due) {
        // A timeout handled earlier in this loop may have removed this one.
        auto it = std::find_if(mon->timeouts.begin(), mon->timeouts.end(), [timeout](const WlPortalTimeout& t) { return t.timeout == timeout; });
        if (it == mon->timeouts.end()) continue;
        arm_portal_timeout(*it);
        dbus_timeout_handle(timeout);
    }
    while (dbus_connection_dispatch(mon->conn) == DBUS_DISPATCH_DATA_REMAINS) {}

    // A colour read that got no reply is sent once more when its pause is over, unless a change has read since.
    if (mon->color_retry_due_ms != 0 && mon->color_retry_due_ms <= wl_now_ms()) {
        mon->color_retry_due_ms = 0;
        if (!mon->color_read_in_flight) send_color_read(mon, true);
    }

    const bool should_notify = mon->dirty_notify;
    const bool dead = mon->disconnected || !dbus_connection_get_is_connected(mon->conn);
    if (dead) {
        wl_portal_retire(win);
    }

    if (should_notify && !win->closing) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_THEME_CHANGED;
        ev.i0 = g_cached_theme.load(std::memory_order_relaxed);
        ev.i1 = ev.i0;
        wl_emit_event(win, ev);
    }
}

DCOMP_API int32_t dcomp_get_system_theme(void) {
    return g_cached_theme.load(std::memory_order_relaxed);
}

// The portal's color-scheme is the desktop's one preference: the shell follows it as the apps do.
DCOMP_API int32_t dcomp_get_shell_theme(void) {
    return dcomp_get_system_theme();
}

DCOMP_API uint32_t dcomp_get_double_click_time_ms(void) {
    return g_cached_double_click_ms.load(std::memory_order_relaxed);
}

DCOMP_API void dcomp_window_get_double_click_size_px(DcompWindow* win, uint32_t* out_w_px, uint32_t* out_h_px) {
    const float scale = (win && win->dpi_scale > 0.0f) ? win->dpi_scale : 1.0f;
    const uint32_t dp = g_cached_drag_threshold_dp.load(std::memory_order_relaxed);
    const uint32_t px = std::max<uint32_t>(4u, static_cast<uint32_t>(std::lround(dp * scale)));
    if (out_w_px) *out_w_px = px;
    if (out_h_px) *out_h_px = px;
}
