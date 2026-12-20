#include "wl_host_internal.h"

#include <dlfcn.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>

// Minimal runtime-loaded libdbus-1 C ABI declarations (zero build-time libdbus-1-dev requirement,
// zero hard runtime link dependency). Works on GNOME, KDE, SteamOS, Debian, Ubuntu, Fedora, etc.
namespace {

struct DBusConnection;
struct DBusMessage;

struct DBusError {
    const char* name;
    const char* message;
    unsigned int dummy1 : 1;
    unsigned int dummy2 : 1;
    unsigned int dummy3 : 1;
    unsigned int dummy4 : 1;
    unsigned int dummy5 : 1;
    void* padding1;
};

struct DBusMessageIter {
    void* dummy1;
    void* dummy2;
    uint32_t dummy3;
    int dummy4;
    int dummy5;
    int dummy6;
    int dummy7;
    int dummy8;
    int dummy9;
    int dummy10;
    int dummy11;
    int pad1;
    void* pad2;
    void* pad3;
};

constexpr int kDbusBusSession = 0;
constexpr int kDbusTypeInvalid = 0;
constexpr int kDbusTypeInt32 = 'i';
constexpr int kDbusTypeUint32 = 'u';
constexpr int kDbusTypeString = 's';
constexpr int kDbusTypeVariant = 'v';

struct DbusApi {
    void* handle{nullptr};
    bool loaded{false};

    void (*error_init)(DBusError*){nullptr};
    void (*error_free)(DBusError*){nullptr};
    int (*error_is_set)(const DBusError*){nullptr};
    DBusConnection* (*bus_get_private)(int, DBusError*){nullptr};
    void (*connection_set_exit_on_disconnect)(DBusConnection*, int){nullptr};
    void (*connection_close)(DBusConnection*){nullptr};
    void (*connection_unref)(DBusConnection*){nullptr};
    int (*connection_get_unix_fd)(DBusConnection*, int*){nullptr};
    int (*connection_read_write)(DBusConnection*, int){nullptr};
    DBusMessage* (*connection_pop_message)(DBusConnection*){nullptr};
    DBusMessage* (*connection_send_with_reply_and_block)(DBusConnection*, DBusMessage*, int, DBusError*){nullptr};
    void (*bus_add_match)(DBusConnection*, const char*, DBusError*){nullptr};
    DBusMessage* (*message_new_method_call)(const char*, const char*, const char*, const char*){nullptr};
    int (*message_append_args)(DBusMessage*, int, ...){nullptr};
    int (*message_iter_init)(DBusMessage*, DBusMessageIter*){nullptr};
    int (*message_iter_get_arg_type)(DBusMessageIter*){nullptr};
    void (*message_iter_recurse)(DBusMessageIter*, DBusMessageIter*){nullptr};
    int (*message_iter_next)(DBusMessageIter*){nullptr};
    void (*message_iter_get_basic)(DBusMessageIter*, void*){nullptr};
    int (*message_is_signal)(DBusMessage*, const char*, const char*){nullptr};
    void (*message_unref)(DBusMessage*){nullptr};

    bool ensure_loaded() {
        if (loaded) return handle != nullptr;
        loaded = true;
        handle = dlopen("libdbus-1.so.3", RTLD_LAZY | RTLD_LOCAL);
        if (!handle) {
            handle = dlopen("libdbus-1.so", RTLD_LAZY | RTLD_LOCAL);
        }
        if (!handle) return false;

        auto load_sym = [&](auto& fn, const char* name) -> bool {
            fn = reinterpret_cast<std::remove_reference_t<decltype(fn)>>(dlsym(handle, name));
            return fn != nullptr;
        };

        const bool ok =
            load_sym(error_init, "dbus_error_init") &&
            load_sym(error_free, "dbus_error_free") &&
            load_sym(error_is_set, "dbus_error_is_set") &&
            load_sym(bus_get_private, "dbus_bus_get_private") &&
            load_sym(connection_set_exit_on_disconnect, "dbus_connection_set_exit_on_disconnect") &&
            load_sym(connection_close, "dbus_connection_close") &&
            load_sym(connection_unref, "dbus_connection_unref") &&
            load_sym(connection_get_unix_fd, "dbus_connection_get_unix_fd") &&
            load_sym(connection_read_write, "dbus_connection_read_write") &&
            load_sym(connection_pop_message, "dbus_connection_pop_message") &&
            load_sym(connection_send_with_reply_and_block, "dbus_connection_send_with_reply_and_block") &&
            load_sym(bus_add_match, "dbus_bus_add_match") &&
            load_sym(message_new_method_call, "dbus_message_new_method_call") &&
            load_sym(message_append_args, "dbus_message_append_args") &&
            load_sym(message_iter_init, "dbus_message_iter_init") &&
            load_sym(message_iter_get_arg_type, "dbus_message_iter_get_arg_type") &&
            load_sym(message_iter_recurse, "dbus_message_iter_recurse") &&
            load_sym(message_iter_next, "dbus_message_iter_next") &&
            load_sym(message_iter_get_basic, "dbus_message_iter_get_basic") &&
            load_sym(message_is_signal, "dbus_message_is_signal") &&
            load_sym(message_unref, "dbus_message_unref");

        if (!ok) {
            dlclose(handle);
            handle = nullptr;
            return false;
        }
        return true;
    }
};

std::mutex g_dbus_api_mutex;
DbusApi g_dbus;
std::atomic<int32_t> g_cached_dark_theme{-1};
std::atomic<uint32_t> g_cached_double_click_ms{0};

bool extract_int_from_variant_iter(const DbusApi& api, DBusMessageIter* iter, int64_t& out_val) {
    DBusMessageIter cur = *iter;
    for (int depth = 0; depth < 4; ++depth) {
        const int type = api.message_iter_get_arg_type(&cur);
        if (type == kDbusTypeVariant) {
            DBusMessageIter sub{};
            api.message_iter_recurse(&cur, &sub);
            cur = sub;
        } else if (type == kDbusTypeUint32) {
            uint32_t v = 0;
            api.message_iter_get_basic(&cur, &v);
            out_val = static_cast<int64_t>(v);
            return true;
        } else if (type == kDbusTypeInt32) {
            int32_t v = 0;
            api.message_iter_get_basic(&cur, &v);
            out_val = static_cast<int64_t>(v);
            return true;
        } else if (type == kDbusTypeString) {
            const char* s = nullptr;
            api.message_iter_get_basic(&cur, &s);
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

bool portal_read_int(const DbusApi& api, DBusConnection* conn, const char* ns, const char* key, int64_t& out_val) {
    if (!conn) return false;
    const char* methods[2] = {"ReadOne", "Read"};
    for (const char* method : methods) {
        DBusMessage* msg = api.message_new_method_call(
            "org.freedesktop.portal.Desktop",
            "/org/freedesktop/portal/desktop",
            "org.freedesktop.portal.Settings",
            method
        );
        if (!msg) continue;
        api.message_append_args(msg, kDbusTypeString, &ns, kDbusTypeString, &key, kDbusTypeInvalid);
        DBusError err{};
        api.error_init(&err);
        DBusMessage* reply = api.connection_send_with_reply_and_block(conn, msg, 250, &err);
        api.message_unref(msg);
        if (api.error_is_set(&err) || !reply) {
            api.error_free(&err);
            if (reply) api.message_unref(reply);
            continue;
        }
        api.error_free(&err);
        DBusMessageIter iter{};
        bool ok = false;
        if (api.message_iter_init(reply, &iter)) {
            ok = extract_int_from_variant_iter(api, &iter, out_val);
        }
        api.message_unref(reply);
        if (ok) return true;
    }
    return false;
}

int32_t fallback_gtk_theme_dark() {
    const char* theme = std::getenv("GTK_THEME");
    if (!theme || !*theme) return 0;
    std::string lower(theme);
    for (char& c : lower) {
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    return (lower.find(":dark") != std::string::npos || lower.find("-dark") != std::string::npos) ? 1 : 0;
}

uint32_t fallback_kdeglobals_double_click_ms() {
    const char* home = std::getenv("HOME");
    if (!home || !*home) return 400u;
    std::ifstream in(std::string(home) + "/.config/kdeglobals");
    if (!in.is_open()) return 400u;
    bool in_kde = false;
    std::string line;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty() || line[0] == '#') continue;
        if (line[0] == '[') {
            in_kde = (line == "[KDE]");
            continue;
        }
        if (in_kde && line.rfind("DoubleClickInterval=", 0) == 0) {
            const long v = std::strtol(line.c_str() + 20, nullptr, 10);
            if (v >= 100 && v <= 2000) {
                return static_cast<uint32_t>(v);
            }
        }
    }
    return 400u;
}

uint32_t clamp_double_click_ms(int64_t val) {
    if (val < 100 || val > 2000) return 400u;
    return static_cast<uint32_t>(val);
}

} // namespace

struct WlPortalMonitor {
    DBusConnection* conn{nullptr};
    int fd{-1};
};

void wl_portal_init(DcompWindow* win) {
    if (!win) return;
    std::lock_guard<std::mutex> lock(g_dbus_api_mutex);
    if (!g_dbus.ensure_loaded()) {
        if (g_cached_dark_theme.load(std::memory_order_relaxed) < 0) {
            g_cached_dark_theme.store(fallback_gtk_theme_dark(), std::memory_order_relaxed);
        }
        if (g_cached_double_click_ms.load(std::memory_order_relaxed) == 0) {
            g_cached_double_click_ms.store(fallback_kdeglobals_double_click_ms(), std::memory_order_relaxed);
        }
        return;
    }

    DBusError err{};
    g_dbus.error_init(&err);
    DBusConnection* conn = g_dbus.bus_get_private(kDbusBusSession, &err);
    if (g_dbus.error_is_set(&err) || !conn) {
        g_dbus.error_free(&err);
        if (conn) {
            g_dbus.connection_close(conn);
            g_dbus.connection_unref(conn);
        }
        if (g_cached_dark_theme.load(std::memory_order_relaxed) < 0) {
            g_cached_dark_theme.store(fallback_gtk_theme_dark(), std::memory_order_relaxed);
        }
        if (g_cached_double_click_ms.load(std::memory_order_relaxed) == 0) {
            g_cached_double_click_ms.store(fallback_kdeglobals_double_click_ms(), std::memory_order_relaxed);
        }
        return;
    }
    g_dbus.error_free(&err);
    g_dbus.connection_set_exit_on_disconnect(conn, 0);

    // Prime color-scheme (org.freedesktop.appearance color-scheme: 1 = prefer dark)
    int64_t color_scheme = 0;
    if (portal_read_int(g_dbus, conn, "org.freedesktop.appearance", "color-scheme", color_scheme)) {
        g_cached_dark_theme.store((color_scheme == 1) ? 1 : 0, std::memory_order_relaxed);
    } else {
        g_cached_dark_theme.store(fallback_gtk_theme_dark(), std::memory_order_relaxed);
    }

    // Prime OS double-click interval (GNOME portal -> KDE portal -> kdeglobals -> 400ms)
    int64_t dbl_ms = 0;
    if (portal_read_int(g_dbus, conn, "org.gnome.desktop.peripherals.mouse", "double-click", dbl_ms) ||
        portal_read_int(g_dbus, conn, "org.kde.kdeglobals.KDE", "DoubleClickInterval", dbl_ms)) {
        g_cached_double_click_ms.store(clamp_double_click_ms(dbl_ms), std::memory_order_relaxed);
    } else {
        g_cached_double_click_ms.store(fallback_kdeglobals_double_click_ms(), std::memory_order_relaxed);
    }

    // Subscribe to live SettingChanged signals from XDG Desktop Portal
    g_dbus.error_init(&err);
    g_dbus.bus_add_match(
        conn,
        "type='signal',interface='org.freedesktop.portal.Settings',member='SettingChanged'",
        &err
    );
    g_dbus.error_free(&err);

    int unix_fd = -1;
    g_dbus.connection_get_unix_fd(conn, &unix_fd);

    auto* mon = new (std::nothrow) WlPortalMonitor();
    if (!mon) {
        g_dbus.connection_close(conn);
        g_dbus.connection_unref(conn);
        return;
    }
    mon->conn = conn;
    mon->fd = unix_fd;
    win->portal = mon;
}

void wl_portal_destroy(DcompWindow* win) {
    if (!win || !win->portal) return;
    WlPortalMonitor* mon = win->portal;
    win->portal = nullptr;
    std::lock_guard<std::mutex> lock(g_dbus_api_mutex);
    if (g_dbus.handle && mon->conn) {
        g_dbus.connection_close(mon->conn);
        g_dbus.connection_unref(mon->conn);
    }
    delete mon;
}

int wl_portal_get_fd(DcompWindow* win) {
    if (!win || !win->portal) return -1;
    return win->portal->fd;
}

void wl_portal_dispatch(DcompWindow* win) {
    if (!win || !win->portal || !win->portal->conn) return;

    bool notify_theme_changed = false;
    int32_t latest_dark = g_cached_dark_theme.load(std::memory_order_relaxed);

    {
        std::lock_guard<std::mutex> lock(g_dbus_api_mutex);
        if (!g_dbus.handle || !win->portal || !win->portal->conn) return;
        DBusConnection* conn = win->portal->conn;
        g_dbus.connection_read_write(conn, 0);
        while (DBusMessage* msg = g_dbus.connection_pop_message(conn)) {
            if (g_dbus.message_is_signal(msg, "org.freedesktop.portal.Settings", "SettingChanged")) {
                DBusMessageIter iter{};
                if (g_dbus.message_iter_init(msg, &iter) &&
                    g_dbus.message_iter_get_arg_type(&iter) == kDbusTypeString) {
                    const char* ns = nullptr;
                    g_dbus.message_iter_get_basic(&iter, &ns);
                    if (g_dbus.message_iter_next(&iter) &&
                        g_dbus.message_iter_get_arg_type(&iter) == kDbusTypeString) {
                        const char* key = nullptr;
                        g_dbus.message_iter_get_basic(&iter, &key);
                        if (ns && key && g_dbus.message_iter_next(&iter)) {
                            int64_t val = 0;
                            if (extract_int_from_variant_iter(g_dbus, &iter, val)) {
                                if (std::strcmp(ns, "org.freedesktop.appearance") == 0 &&
                                    std::strcmp(key, "color-scheme") == 0) {
                                    latest_dark = (val == 1) ? 1 : 0;
                                    g_cached_dark_theme.store(latest_dark, std::memory_order_relaxed);
                                    notify_theme_changed = true;
                                } else if (std::strcmp(key, "double-click") == 0 ||
                                           std::strcmp(key, "DoubleClickInterval") == 0) {
                                    g_cached_double_click_ms.store(clamp_double_click_ms(val), std::memory_order_relaxed);
                                    notify_theme_changed = true;
                                }
                            }
                        }
                    }
                }
            }
            g_dbus.message_unref(msg);
        }
    }

    if (notify_theme_changed) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_THEME_CHANGED;
        ev.i0 = (latest_dark > 0) ? 1 : 0;
        wl_emit_event(win, ev);
    }
}

DCOMP_API int32_t dcomp_get_system_dark_theme(void) {
    const int32_t cached = g_cached_dark_theme.load(std::memory_order_relaxed);
    if (cached >= 0) {
        return cached;
    }
    std::lock_guard<std::mutex> lock(g_dbus_api_mutex);
    int32_t result = fallback_gtk_theme_dark();
    if (g_dbus.ensure_loaded()) {
        DBusError err{};
        g_dbus.error_init(&err);
        DBusConnection* conn = g_dbus.bus_get_private(kDbusBusSession, &err);
        if (!g_dbus.error_is_set(&err) && conn) {
            g_dbus.connection_set_exit_on_disconnect(conn, 0);
            int64_t scheme = 0;
            if (portal_read_int(g_dbus, conn, "org.freedesktop.appearance", "color-scheme", scheme)) {
                result = (scheme == 1) ? 1 : 0;
            }
        }
        g_dbus.error_free(&err);
        if (conn) {
            g_dbus.connection_close(conn);
            g_dbus.connection_unref(conn);
        }
    }
    g_cached_dark_theme.store(result, std::memory_order_relaxed);
    return result;
}

DCOMP_API uint32_t dcomp_get_double_click_time_ms(void) {
    const uint32_t cached = g_cached_double_click_ms.load(std::memory_order_relaxed);
    if (cached >= 100u && cached <= 2000u) {
        return cached;
    }
    std::lock_guard<std::mutex> lock(g_dbus_api_mutex);
    uint32_t result = fallback_kdeglobals_double_click_ms();
    if (g_dbus.ensure_loaded()) {
        DBusError err{};
        g_dbus.error_init(&err);
        DBusConnection* conn = g_dbus.bus_get_private(kDbusBusSession, &err);
        if (!g_dbus.error_is_set(&err) && conn) {
            g_dbus.connection_set_exit_on_disconnect(conn, 0);
            int64_t ms = 0;
            if (portal_read_int(g_dbus, conn, "org.gnome.desktop.peripherals.mouse", "double-click", ms) ||
                portal_read_int(g_dbus, conn, "org.kde.kdeglobals.KDE", "DoubleClickInterval", ms)) {
                result = clamp_double_click_ms(ms);
            }
        }
        g_dbus.error_free(&err);
        if (conn) {
            g_dbus.connection_close(conn);
            g_dbus.connection_unref(conn);
        }
    }
    g_cached_double_click_ms.store(result, std::memory_order_relaxed);
    return result;
}
