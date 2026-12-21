// A stand-in for a version-1 XDG Desktop Portal Settings interface (xdg-desktop-portal 1.14 and earlier), for the
// harness's portal checks (WaylandSuite L3-5): on the session bus it owns org.freedesktop.portal.Desktop and answers
// org.freedesktop.portal.Settings.Read (no ReadOne: libdbus answers that with UnknownMethod) and the interface's
// version property (1), and emits SettingChanged, for org.freedesktop.appearance color-scheme only.
//
// Driven by commands on stdin, one per line, each answered on stdout with one line:
//   set <n>        sets the colour scheme to n and emits SettingChanged with it            -> "ok set <n>"
//   burst <k> <n>  emits SettingChanged k times, alternating between 1 and 2 and ending on n
//                  (the value Read answers from then on)                                   -> "ok burst <k> <n>"
//   hold           stops answering Read: each call is kept with the value it would have
//                  had then                                                                -> "ok hold"
//   release        answers the kept calls, newest first (so a client with two reads out
//                  would see the older answer last), and answers at once again             -> "ok release <count>"
//   drop           forgets the kept calls without answering them (a portal that lost
//                  them), and answers at once again                                        -> "ok drop <count>"
//   fail           answers each Read from then on with the portal's NotFound error, as for
//                  a setting it doesn't have (release or drop answers at once again)      -> "ok fail"
//   noreply        answers each Read from then on with NoReply, the error libdbus gives a
//                  call whose deadline passed (release or drop answers at once again)     -> "ok noreply"
//   count          -> "reads <calls so far> held <kept now>"
//   quit           exits                                                                   -> "ok quit"
// It prints "ready" once it owns the name, and exits when stdin closes.
#include <dbus/dbus.h>
#include <poll.h>
#include <unistd.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sstream>
#include <string>
#include <vector>

namespace {

constexpr const char* kName = "org.freedesktop.portal.Desktop";
constexpr const char* kPath = "/org/freedesktop/portal/desktop";
constexpr const char* kSettings = "org.freedesktop.portal.Settings";
constexpr const char* kNamespace = "org.freedesktop.appearance";
constexpr const char* kKey = "color-scheme";

struct HeldRead {
    DBusMessage* call;
    dbus_uint32_t value;
};

struct Portal {
    DBusConnection* conn{nullptr};
    dbus_uint32_t value{0};
    bool holding{false};
    const char* failing{nullptr};
    unsigned long reads{0};
    std::vector<HeldRead> held;
};

void say(const std::string& line) {
    std::printf("%s\n", line.c_str());
    std::fflush(stdout);
}

// v1's Read returns the value in a variant of its own: (v) holding v holding u.
void reply_read(Portal& p, DBusMessage* call, dbus_uint32_t value) {
    DBusMessage* reply = dbus_message_new_method_return(call);
    DBusMessageIter it, outer, inner;
    dbus_message_iter_init_append(reply, &it);
    dbus_message_iter_open_container(&it, DBUS_TYPE_VARIANT, "v", &outer);
    dbus_message_iter_open_container(&outer, DBUS_TYPE_VARIANT, "u", &inner);
    dbus_message_iter_append_basic(&inner, DBUS_TYPE_UINT32, &value);
    dbus_message_iter_close_container(&outer, &inner);
    dbus_message_iter_close_container(&it, &outer);
    dbus_connection_send(p.conn, reply, nullptr);
    dbus_message_unref(reply);
}

void reply_error(Portal& p, DBusMessage* call, const char* name, const char* text) {
    DBusMessage* reply = dbus_message_new_error(call, name, text);
    dbus_connection_send(p.conn, reply, nullptr);
    dbus_message_unref(reply);
}

void emit_changed(Portal& p, dbus_uint32_t value) {
    DBusMessage* sig = dbus_message_new_signal(kPath, kSettings, "SettingChanged");
    DBusMessageIter it, var;
    dbus_message_iter_init_append(sig, &it);
    dbus_message_iter_append_basic(&it, DBUS_TYPE_STRING, &kNamespace);
    dbus_message_iter_append_basic(&it, DBUS_TYPE_STRING, &kKey);
    dbus_message_iter_open_container(&it, DBUS_TYPE_VARIANT, "u", &var);
    dbus_message_iter_append_basic(&var, DBUS_TYPE_UINT32, &value);
    dbus_message_iter_close_container(&it, &var);
    dbus_connection_send(p.conn, sig, nullptr);
    dbus_message_unref(sig);
}

DBusHandlerResult handle(DBusConnection*, DBusMessage* msg, void* data) {
    Portal& p = *static_cast<Portal*>(data);
    if (dbus_message_is_method_call(msg, kSettings, "Read")) {
        const char* ns = nullptr;
        const char* key = nullptr;
        if (!dbus_message_get_args(msg, nullptr, DBUS_TYPE_STRING, &ns, DBUS_TYPE_STRING, &key, DBUS_TYPE_INVALID)) {
            reply_error(p, msg, DBUS_ERROR_INVALID_ARGS, "Read takes (ss)");
        } else if (std::strcmp(ns, kNamespace) != 0 || std::strcmp(key, kKey) != 0) {
            reply_error(p, msg, "org.freedesktop.portal.Error.NotFound", "Requested setting not found");
        } else {
            ++p.reads;
            if (p.failing) {
                reply_error(p, msg, p.failing, "Requested setting not answered");
            } else if (p.holding) {
                dbus_message_ref(msg);
                p.held.push_back({msg, p.value});
            } else {
                reply_read(p, msg, p.value);
            }
        }
        return DBUS_HANDLER_RESULT_HANDLED;
    }
    if (dbus_message_is_method_call(msg, DBUS_INTERFACE_PROPERTIES, "Get")) {
        const char* iface = nullptr;
        const char* prop = nullptr;
        if (dbus_message_get_args(msg, nullptr, DBUS_TYPE_STRING, &iface, DBUS_TYPE_STRING, &prop, DBUS_TYPE_INVALID) &&
            std::strcmp(iface, kSettings) == 0 && std::strcmp(prop, "version") == 0) {
            DBusMessage* reply = dbus_message_new_method_return(msg);
            DBusMessageIter it, var;
            const dbus_uint32_t version = 1;
            dbus_message_iter_init_append(reply, &it);
            dbus_message_iter_open_container(&it, DBUS_TYPE_VARIANT, "u", &var);
            dbus_message_iter_append_basic(&var, DBUS_TYPE_UINT32, &version);
            dbus_message_iter_close_container(&it, &var);
            dbus_connection_send(p.conn, reply, nullptr);
            dbus_message_unref(reply);
        } else {
            reply_error(p, msg, DBUS_ERROR_UNKNOWN_PROPERTY, "No such property");
        }
        return DBUS_HANDLER_RESULT_HANDLED;
    }
    // Anything else, ReadOne included, is answered with UnknownMethod by libdbus.
    return DBUS_HANDLER_RESULT_NOT_YET_HANDLED;
}

void command(Portal& p, const std::string& line) {
    std::istringstream in(line);
    std::string verb;
    in >> verb;
    if (verb == "set") {
        long n = 0;
        in >> n;
        p.value = static_cast<dbus_uint32_t>(n);
        emit_changed(p, p.value);
        dbus_connection_flush(p.conn);
        say("ok set " + std::to_string(n));
    } else if (verb == "burst") {
        long k = 0, n = 0;
        in >> k >> n;
        const long other = n == 1 ? 2 : 1;
        for (long i = k - 1; i >= 0; --i) {
            p.value = static_cast<dbus_uint32_t>(i % 2 == 0 ? n : other);
            emit_changed(p, p.value);
        }
        dbus_connection_flush(p.conn);
        say("ok burst " + std::to_string(k) + " " + std::to_string(n));
    } else if (verb == "hold") {
        p.holding = true;
        say("ok hold");
    } else if (verb == "release") {
        p.holding = false;
        p.failing = nullptr;
        const size_t count = p.held.size();
        for (auto it = p.held.rbegin(); it != p.held.rend(); ++it) {
            reply_read(p, it->call, it->value);
            dbus_message_unref(it->call);
        }
        p.held.clear();
        dbus_connection_flush(p.conn);
        say("ok release " + std::to_string(count));
    } else if (verb == "drop") {
        p.holding = false;
        p.failing = nullptr;
        const size_t count = p.held.size();
        for (HeldRead& h : p.held) dbus_message_unref(h.call);
        p.held.clear();
        say("ok drop " + std::to_string(count));
    } else if (verb == "fail") {
        p.failing = "org.freedesktop.portal.Error.NotFound";
        say("ok fail");
    } else if (verb == "noreply") {
        p.failing = DBUS_ERROR_NO_REPLY;
        say("ok noreply");
    } else if (verb == "count") {
        say("reads " + std::to_string(p.reads) + " held " + std::to_string(p.held.size()));
    } else if (verb == "quit") {
        say("ok quit");
        std::exit(0);
    } else {
        say("error unknown command: " + line);
    }
}

} // namespace

int main(int argc, char** argv) {
    Portal p;
    if (argc > 1) p.value = static_cast<dbus_uint32_t>(std::strtoul(argv[1], nullptr, 10));
    DBusError err;
    dbus_error_init(&err);
    p.conn = dbus_bus_get_private(DBUS_BUS_SESSION, &err);
    if (!p.conn) {
        std::fprintf(stderr, "wl_fake_portal: no session bus: %s\n", err.message);
        return 2;
    }
    dbus_connection_set_exit_on_disconnect(p.conn, TRUE);
    if (dbus_bus_request_name(p.conn, kName, DBUS_NAME_FLAG_DO_NOT_QUEUE, &err) != DBUS_REQUEST_NAME_REPLY_PRIMARY_OWNER) {
        std::fprintf(stderr, "wl_fake_portal: can't own %s: %s\n", kName, dbus_error_is_set(&err) ? err.message : "taken");
        return 2;
    }
    dbus_connection_add_filter(p.conn, handle, &p, nullptr);
    say("ready");

    int fd = -1;
    dbus_connection_get_unix_fd(p.conn, &fd);
    std::string pending;
    for (;;) {
        while (dbus_connection_dispatch(p.conn) == DBUS_DISPATCH_DATA_REMAINS) {}
        pollfd fds[2] = {{STDIN_FILENO, POLLIN, 0}, {fd, static_cast<short>(POLLIN | (dbus_connection_has_messages_to_send(p.conn) ? POLLOUT : 0)), 0}};
        if (poll(fds, 2, -1) < 0) continue;
        if (fds[1].revents) {
            if (!dbus_connection_read_write(p.conn, 0)) return 0;
        }
        if (fds[0].revents) {
            char buf[512];
            const ssize_t n = read(STDIN_FILENO, buf, sizeof(buf));
            if (n <= 0) return 0;
            pending.append(buf, static_cast<size_t>(n));
            for (size_t nl; (nl = pending.find('\n')) != std::string::npos;) {
                const std::string line = pending.substr(0, nl);
                pending.erase(0, nl + 1);
                if (!line.empty()) command(p, line);
            }
        }
    }
}
