#include "wl_ime_state.h"
#include "wl_ime_utf.h"
#include "wl_keymap.h"
#include "wl_plane_geometry.h"

#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

static void require_cond(bool cond, const char* msg) {
    if (!cond) {
        std::fprintf(stderr, "wl_keymap_test FAILED: %s\n", msg);
        std::exit(1);
    }
}

// ---- Keyboard ----

struct Keyboard {
    xkb_context* ctx{xkb_context_new(XKB_CONTEXT_NO_FLAGS)};
    xkb_keymap* map{nullptr};
    xkb_state* state{nullptr};
    std::unordered_map<uint32_t, WlPressedKey> pressed;

    explicit Keyboard(const char* layout) {
        xkb_rule_names names{};
        names.rules = "evdev";
        names.model = "pc105";
        names.layout = layout;
        map = xkb_keymap_new_from_names(ctx, &names, XKB_KEYMAP_COMPILE_NO_FLAGS);
        require_cond(map != nullptr, "keymap failed to compile");
        state = xkb_state_new(map);
    }
    // Like wtype and on-screen keyboards: codes from KEY_ESC up, one symbol per key.
    explicit Keyboard(const std::vector<const char*>& syms) {
        std::string codes;
        std::string keys;
        for (size_t i = 0; i < syms.size(); ++i) {
            const std::string name = "<K" + std::to_string(i + 1) + ">";
            codes += name + " = " + std::to_string(i + 9) + ";\n";
            keys += "key " + name + " {[" + syms[i] + "]};\n";
        }
        const std::string text = "xkb_keymap {\nxkb_keycodes \"v\" { minimum = 8; maximum = 255;\n" + codes +
            "};\nxkb_types \"v\" { include \"complete\" };\nxkb_compatibility \"v\" { include \"complete\" };\n" +
            "xkb_symbols \"v\" {\n" + keys + "};\n};";
        map = xkb_keymap_new_from_string(ctx, text.c_str(), XKB_KEYMAP_FORMAT_TEXT_V1, XKB_KEYMAP_COMPILE_NO_FLAGS);
        require_cond(map != nullptr, "virtual keymap failed to compile");
        state = xkb_state_new(map);
    }
    ~Keyboard() {
        xkb_state_unref(state);
        xkb_keymap_unref(map);
        xkb_context_unref(ctx);
    }
    Keyboard(const Keyboard&) = delete;
    Keyboard& operator=(const Keyboard&) = delete;

    // As on the wire: the key event is resolved before the modifier update it causes.
    int32_t press(uint32_t key) {
        const int32_t vk = wl_resolve_key(state, pressed, key, true).vk;
        xkb_state_update_key(state, key + 8u, XKB_KEY_DOWN);
        return vk;
    }
    int32_t release(uint32_t key) {
        const int32_t vk = wl_resolve_key(state, pressed, key, false).vk;
        xkb_state_update_key(state, key + 8u, XKB_KEY_UP);
        return vk;
    }
    int32_t tap(uint32_t key) {
        const int32_t vk = press(key);
        require_cond(release(key) == vk, "key-up identity differs from key-down");
        return vk;
    }
};

static void test_modifiers_do_not_change_key_identity() {
    Keyboard de("de");
    de.press(KEY_RIGHTALT);
    require_cond((wl_query_xkb_modifiers(de.state) & DCOMP_MOD_ALT_GRAPH) != 0, "AltGr modifier missing");
    require_cond(xkb_state_key_get_utf32(de.state, KEY_8 + 8u) == '[', "German AltGr+8 must type '['");
    require_cond(de.tap(KEY_8) == '8', "German AltGr+8 must stay key 8");
    de.release(KEY_RIGHTALT);

    de.press(KEY_LEFTSHIFT);
    require_cond(de.tap(KEY_7) == '7', "German Shift+7 must stay key 7, not Slash");
    require_cond(de.tap(KEY_COMMA) == 0xBC, "German Shift+comma must stay Comma, not Semicolon");
    require_cond(de.tap(KEY_A) == 'A', "Shift+A must be key A");
    de.release(KEY_LEFTSHIFT);
    require_cond(de.tap(KEY_102ND) == 0xE2, "ISO '<' key must be VK_OEM_102, not Comma");
    require_cond(de.tap(KEY_Y) == 'Z', "letters must follow the active layout");

    for (const char* layout : {"fr", "be", "cz"}) {
        Keyboard kb(layout);
        const char* digits = "1234567890";
        for (uint32_t i = 0; i < 10; ++i) {
            require_cond(kb.tap(KEY_1 + i) == digits[i], "digit row must report digits without Shift");
            kb.press(KEY_LEFTSHIFT);
            require_cond(kb.tap(KEY_1 + i) == digits[i], "digit row must report digits with Shift");
            kb.release(KEY_LEFTSHIFT);
        }
    }
    Keyboard ru("ru");
    require_cond(ru.tap(KEY_C) == 'C', "non-Latin layouts must fall back to the physical key");
}

static void test_virtual_keyboard_symbols_win_over_key_codes() {
    Keyboard kb(std::vector<const char*>{"a", "BackSpace", "minus", "Z", "Return", "7", "Left"});
    require_cond(kb.tap(1) == 'A', "virtual 'a' on KEY_ESC");
    require_cond(kb.tap(KEY_1) == 0x08, "virtual BackSpace on the digit row must stay BackSpace");
    require_cond(kb.tap(KEY_2) == 0xBD, "virtual minus on the digit row must stay Minus");
    require_cond(kb.tap(KEY_3) == 'Z', "a level-0 capital must report its letter");
    require_cond(kb.tap(KEY_4) == 0x0D, "virtual Return on the digit row must stay Enter");
    require_cond(kb.tap(KEY_5) == '7', "virtual 7 must report 7");
    require_cond(kb.tap(KEY_6) == 0x25, "virtual Left on the digit row must stay Left");
}

static void test_keypad_follows_numlock() {
    Keyboard us("us");
    require_cond(us.tap(KEY_KP7) == 0x24, "NumLock off: keypad 7 must be Home");
    require_cond(us.tap(KEY_KP9) == 0x21, "NumLock off: keypad 9 must be PageUp");
    require_cond(us.tap(KEY_KP3) == 0x22, "NumLock off: keypad 3 must be PageDown");
    require_cond(us.tap(KEY_KP1) == 0x23, "NumLock off: keypad 1 must be End");
    require_cond(us.tap(KEY_KP4) == 0x25, "NumLock off: keypad 4 must be Left");
    require_cond(us.tap(KEY_KP8) == 0x26, "NumLock off: keypad 8 must be Up");
    require_cond(us.tap(KEY_KP6) == 0x27, "NumLock off: keypad 6 must be Right");
    require_cond(us.tap(KEY_KP2) == 0x28, "NumLock off: keypad 2 must be Down");
    require_cond(us.tap(KEY_KP0) == 0x2D, "NumLock off: keypad 0 must be Insert");
    require_cond(us.tap(KEY_KPDOT) == 0x2E, "NumLock off: keypad dot must be Delete");

    us.tap(KEY_NUMLOCK);
    require_cond(us.tap(KEY_KP7) == 0x67, "NumLock on: keypad 7 must be NumPad7");
    require_cond(us.tap(KEY_KPDOT) == 0x6E, "NumLock on: keypad dot must be NumPadDot");

    // NumLock toggled while the key is held: key-up must still match key-down.
    require_cond(us.press(KEY_KP7) == 0x67, "keypad 7 down");
    us.tap(KEY_NUMLOCK);
    require_cond(us.release(KEY_KP7) == 0x67, "held keypad key changed identity before key-up");
}

// ---- UTF-8 / UTF-16 ----

static void test_utf_conversion() {
    const std::string utf8 = "A\xE6\x97\xA5\xE6\x9C\xAC\xF0\xA0\x80\x80Z"; // A 日 本 U+20000 Z
    const std::vector<uint16_t> u16 = {'A', 0x65E5, 0x672C, 0xD840, 0xDC00, 'Z'};
    require_cond(wl_utf8_to_utf16(utf8) == u16, "UTF-8 to UTF-16 mismatch");
    require_cond(wl_utf16_to_utf8(u16.data(), static_cast<int32_t>(u16.size())) == utf8, "UTF-16 to UTF-8 mismatch");
    require_cond(wl_utf8_byte_offset_to_utf16(utf8, -1) == -1, "negative offset must stay -1");
    require_cond(wl_utf8_byte_offset_to_utf16(utf8, 7) == 3, "offset before surrogate pair mismatch");
    require_cond(wl_utf8_byte_offset_to_utf16(utf8, 9) == 3, "offset inside a character must map to its start");
    require_cond(wl_utf8_byte_offset_to_utf16(utf8, 11) == 5, "offset after surrogate pair mismatch");
    require_cond(wl_utf8_byte_offset_to_utf16(utf8, 99) == 6, "offset past the end must clamp");

    const std::vector<uint16_t> bad = {0xFFFD, 0xFFFD, 'x'};
    require_cond(wl_utf8_to_utf16("\xC0\x80x") == bad, "overlong sequence must become U+FFFD");
    require_cond(wl_utf8_to_utf16("\xE6\x97").size() == 2, "truncated sequence must become U+FFFD per byte");
    require_cond(wl_utf8_to_utf16("\xED\xA0\x80").size() == 3, "encoded surrogate must become U+FFFD");

    std::string out;
    int32_t cursor = -1;
    int32_t anchor = -1;
    // Lone surrogates and NUL become U+FFFD before offsets are computed.
    const std::vector<uint16_t> dirty = {'a', 0xD800, 0x0000, 0xDC00, 'b'};
    wl_encode_surrounding_utf8(dirty.data(), 5, 4, 1, 64, out, cursor, anchor);
    require_cond(out == "a\xEF\xBF\xBD\xEF\xBF\xBD\xEF\xBF\xBD" "b" && anchor == 1 && cursor == 10, "sanitized text mismatch");

    // Truncation keeps whole characters and valid offsets.
    const std::vector<uint16_t> many(3000, 0x65E5);
    wl_encode_surrounding_utf8(many.data(), 3000, 1500, 1500, 3800, out, cursor, anchor);
    require_cond(out.size() <= 3800 && out.size() % 3 == 0 && cursor % 3 == 0 && cursor == anchor, "bad truncation");
    require_cond(cursor > 1000 && cursor < static_cast<int32_t>(out.size()) - 1000, "truncation must keep context on both sides");
}

// ---- text-input-v3 ----

struct FakeTextInput final : WlImeSink {
    std::string requests; // one token per request since the last take()
    uint32_t commits{0};
    std::vector<std::string> updates;
    WlImeStateMachine sm;
    void (*on_update)(FakeTextInput&){nullptr};

    void enable() override { requests += "enable "; }
    void disable() override { requests += "disable "; }
    void set_content_type(uint32_t hint, uint32_t purpose) override {
        requests += "type:" + std::to_string(hint) + "/" + std::to_string(purpose) + " ";
    }
    void set_cursor_rectangle(int32_t x, int32_t y, int32_t w, int32_t h) override {
        requests += "rect:" + std::to_string(x) + "," + std::to_string(y) + "," + std::to_string(w) + "," + std::to_string(h) + " ";
    }
    void set_surrounding_text(const char* utf8, int32_t cursor, int32_t anchor) override {
        requests += std::string("text:") + utf8 + "@" + std::to_string(cursor) + ":" + std::to_string(anchor) + " ";
    }
    void set_text_change_cause(uint32_t cause) override { requests += cause == 0 ? "by-ime " : "by-other "; }
    void commit() override {
        ++commits;
        requests += "commit ";
    }
    void emit_update(const DcompImeUpdate& u) override {
        std::string s = std::to_string(u.session_id) + ":";
        if (u.flags & DCOMP_IME_FLAG_CLEAR_PREEDIT) s += " clear";
        if (u.flags & DCOMP_IME_FLAG_DELETE_SURROUND) {
            s += " delete " + std::to_string(u.delete_before_u16) + "," + std::to_string(u.delete_after_u16);
        }
        if (u.flags & DCOMP_IME_FLAG_COMMIT) s += " commit " + wl_utf16_to_utf8(u.commit_utf16, static_cast<int32_t>(u.commit_len));
        if (u.flags & DCOMP_IME_FLAG_PREEDIT) {
            s += " preedit " + wl_utf16_to_utf8(u.preedit_utf16, static_cast<int32_t>(u.preedit_len)) + "@" +
                std::to_string(u.preedit_cursor_start) + ":" + std::to_string(u.preedit_cursor_end);
        }
        updates.push_back(s);
        if (on_update) on_update(*this);
    }

    std::string take() { return std::exchange(requests, {}); }
    std::string take_update() {
        require_cond(updates.size() == 1, "expected exactly one host update");
        std::string u = updates.front();
        updates.clear();
        return u;
    }

    void edit(
        uint64_t session, const std::vector<uint16_t>& text, int32_t cursor, int32_t anchor, bool from_ime = false,
        int32_t purpose = DCOMP_IME_PURPOSE_NORMAL
    ) {
        DcompImeState st{};
        st.struct_size = sizeof(st);
        st.flags = DCOMP_IME_STATE_ENABLED | DCOMP_IME_STATE_HAS_SURROUNDING | (from_ime ? DCOMP_IME_STATE_FROM_IME : 0u);
        st.session_id = session;
        st.purpose = purpose;
        st.surrounding_utf16 = text.data();
        st.surrounding_len = static_cast<uint32_t>(text.size());
        st.surrounding_cursor = cursor;
        st.surrounding_anchor = anchor;
        sm.on_set_state(*this, st, 1.0f);
    }
    void move_cursor_rect(uint64_t session, int32_t x, int32_t y, int32_t w, int32_t h, float scale) {
        DcompImeState st{};
        st.struct_size = sizeof(st);
        st.flags = DCOMP_IME_STATE_ENABLED | DCOMP_IME_STATE_HAS_CURSOR_RECT;
        st.session_id = session;
        st.cursor_x_px = x;
        st.cursor_y_px = y;
        st.cursor_w_px = w;
        st.cursor_h_px = h;
        sm.on_set_state(*this, st, scale);
    }
    void blur() {
        DcompImeState st{};
        st.struct_size = sizeof(st);
        sm.on_set_state(*this, st, 1.0f);
    }
    void done(uint32_t serial) { sm.on_done(*this, serial, 1.0f); }
    void done() { done(commits); }
};

static void test_ime_edits() {
    FakeTextInput ti;
    ti.sm.on_enter(ti, 1.0f);
    require_cond(ti.take().empty(), "focus without an editor must not enable text input");

    // "a[漢]b" with a backwards selection: deletion counts from the selection edges.
    ti.edit(1, {'a', 0x6F22, 'b'}, 2, 1);
    require_cond(ti.take() == "enable type:0/0 text:a\xE6\xBC\xA2" "b@4:1 by-other commit ", "enable batch mismatch");
    ti.sm.on_delete_surrounding(1, 1);
    ti.sm.on_commit_string("X");
    ti.sm.on_preedit("\xE3\x81\x8B", 3, 3);
    ti.done();
    require_cond(ti.take_update() == "1: delete 1,1 commit X preedit \xE3\x81\x8B@1:1", "edit batch mismatch");
    ti.edit(1, {'X'}, 1, 1, /*from_ime=*/true);
    require_cond(ti.take() == "text:X@1:1 by-ime commit ", "IME edit must be reported as caused by the IME");
    ti.edit(1, {'X'}, 1, 1);
    require_cond(ti.take().empty(), "unchanged state must not be sent again");

    // KWin repeats the current preedit after every commit.
    ti.sm.on_preedit("\xE3\x81\x8B", 3, 3);
    ti.done();
    require_cond(ti.updates.empty(), "an echoed preedit must not edit the field again");
    ti.sm.on_preedit("\xE3\x81\x8B", 0, 3);
    ti.done();
    require_cond(ti.take_update() == "1: clear preedit \xE3\x81\x8B@0:1", "a moved preedit cursor must be applied");
    ti.done();
    require_cond(ti.take_update() == "1: clear", "an empty done must end the composition");
    ti.done();
    require_cond(ti.updates.empty(), "a second empty done must do nothing");

    // Two surrogate pairs before the cursor: 4 bytes = 1 character = 2 UTF-16 units.
    ti.edit(1, {0xD840, 0xDC00, 0xD840, 0xDC01}, 4, 4);
    ti.sm.on_delete_surrounding(4, 0);
    ti.done();
    require_cond(ti.take_update() == "1: delete 2,0", "deletion must cover the whole surrogate pair");
}

static void test_ime_focus_and_sessions() {
    FakeTextInput ti;
    ti.edit(1, {'1'}, 1, 1);
    require_cond(ti.take().empty(), "nothing may be sent before the surface has text-input focus");
    ti.sm.on_enter(ti, 1.0f);
    require_cond(ti.take() == "enable type:0/0 text:1@1:1 by-other commit ", "enter must enable the waiting editor");

    ti.sm.on_preedit("x", 1, 1);
    ti.done();
    ti.updates.clear();
    ti.sm.on_leave(ti);
    require_cond(ti.take_update() == "1: clear" && ti.take().empty(), "leave must only clear the preedit");
    ti.sm.on_enter(ti, 1.0f);
    require_cond(ti.take() == "enable type:0/0 text:1@1:1 by-other commit ", "re-enter must resend all state");

    // Switching editors: the old one is disabled, and its late batches are dropped.
    const uint32_t old_serial = ti.commits;
    ti.sm.on_commit_string("buffered");
    ti.edit(2, {'2'}, 1, 1);
    require_cond(ti.take() == "disable commit enable type:0/0 text:2@1:1 by-other commit ", "editor switch mismatch");
    ti.done();
    ti.sm.on_commit_string("late");
    ti.done(old_serial);
    require_cond(ti.updates.empty(), "text of the previous editor leaked into the new one");

    ti.blur();
    require_cond(ti.take() == "disable commit ", "blur must disable text input");
    ti.sm.on_commit_string("stray");
    ti.done();
    require_cond(ti.updates.empty(), "an edit was applied without a focused editor");

    // A replaced text-input object starts counting commits at zero again.
    ti.edit(3, {'3'}, 1, 1);
    ti.sm.on_text_input_destroyed(ti);
    ti.commits = 0;
    ti.sm.on_enter(ti, 1.0f);
    ti.sm.on_commit_string("ok");
    ti.done();
    require_cond(ti.take_update() == "3: commit ok", "serials must restart with a new text-input object");
}

static void test_ime_password() {
    FakeTextInput ti;
    ti.sm.on_enter(ti, 1.0f);
    ti.edit(1, {'s', '3', 'c'}, 3, 3, false, DCOMP_IME_PURPOSE_PASSWORD);
    require_cond(ti.take() == "enable type:128/8 commit ", "password field must send its type and no text");
    ti.edit(1, {'s', '3', 'c', 'r'}, 4, 4, false, DCOMP_IME_PURPOSE_PASSWORD);
    require_cond(ti.take().empty(), "password edits must not be sent");
}

static void test_ime_serials() {
    FakeTextInput ti;
    ti.sm.on_enter(ti, 1.0f);
    ti.edit(1, {'a'}, 1, 1);
    ti.edit(1, {'a', 'b'}, 2, 2);
    ti.take();
    // done(1) crossed our second commit: apply the edit, hold our state until done(2).
    ti.sm.on_commit_string("c");
    ti.done(1);
    require_cond(ti.take_update() == "1: commit c", "an edit with a stale serial must still apply");
    ti.edit(1, {'a', 'b', 'c'}, 3, 3, true);
    require_cond(ti.take().empty(), "state must be held back until a matching done");
    ti.done(2);
    require_cond(ti.take() == "text:abc@3:3 by-ime commit ", "matching done must release the held state");
}

static void test_ime_reset() {
    FakeTextInput ti;
    ti.sm.on_enter(ti, 1.0f);
    ti.edit(1, {'a'}, 1, 1);
    ti.take();
    ti.sm.on_reset(ti, 7, 1.0f);
    require_cond(ti.take().empty(), "reset of another session must be ignored");

    // The host may reset from inside the update callback (an input filter dropped the preedit).
    ti.on_update = [](FakeTextInput& t) {
        t.on_update = nullptr;
        t.sm.on_reset(t, 1, 1.0f);
    };
    const uint32_t before = ti.commits;
    ti.sm.on_preedit("n", 1, 1);
    ti.done();
    require_cond(ti.take() == "disable commit enable type:0/0 text:a@1:1 by-other commit ", "reset must re-enable the editor");
    ti.updates.clear();
    ti.sm.on_preedit("ni", 2, 2);
    ti.done(before);
    require_cond(ti.updates.empty(), "a batch from before the reset must be dropped");
    ti.sm.on_preedit("n", 1, 1);
    ti.done();
    require_cond(ti.take_update() == "1: preedit n@1:1", "the first preedit after a reset must be applied");
}

static void test_ime_cursor_rect() {
    FakeTextInput ti;
    ti.sm.on_enter(ti, 2.0f);
    ti.move_cursor_rect(1, 101, 50, 1, 40, 2.0f);
    require_cond(ti.take() == "enable type:0/0 rect:51,25,1,20 commit ", "cursor rect must be in logical pixels");
    ti.move_cursor_rect(1, 120, 50, 1, 40, 2.0f);
    require_cond(ti.take() == "rect:60,25,1,20 commit ", "caret move must send only the rect");
}

// ---- Plane geometry ----

static void test_plane_geometry() {
    const wl_fixed_t unset = wl_fixed_from_int(-1);
    const WlPlaneRect box{13.0f, 0.0f, 26.0f, 100.0f};

    // 13..26 px at 125% is 10.4..20.8 logical: the plane must cover the punched hole on both sides.
    WlPlaneGeometry g = wl_plane_geometry(box, box, 640, 480, 1.25f);
    require_cond(g.visible && g.x == 10 && g.x + g.w == 21 && g.y == 0 && g.h == 80, "fractional edges must round outward");
    require_cond(g.src_x == unset && g.src_w == unset, "an unclipped plane must show the whole buffer");
    // 26 / 1.3 is exactly 20, which float division slightly overshoots.
    g = wl_plane_geometry({0.0f, 0.0f, 26.0f, 26.0f}, {0.0f, 0.0f, 26.0f, 26.0f}, 0, 0, 1.3f);
    require_cond(g.w == 20 && g.h == 20, "exact edges must not grow");

    // Scrolled half out at the top: crop the content instead of squashing it.
    const WlPlaneRect scrolled{0.0f, -100.0f, 200.0f, 100.0f};
    const WlPlaneRect viewport{0.0f, 0.0f, 200.0f, 400.0f};
    g = wl_plane_geometry(scrolled, viewport, 400, 1000, 1.0f);
    require_cond(g.x == 0 && g.y == 0 && g.w == 200 && g.h == 100, "clipped plane must cover the visible part");
    require_cond(
        g.src_x == 0 && g.src_y == wl_fixed_from_int(500) && g.src_w == wl_fixed_from_int(400) && g.src_h == wl_fixed_from_int(500),
        "clipped plane must show the matching part of the content"
    );
    g = wl_plane_geometry(scrolled, viewport, 0, 0, 1.0f);
    require_cond(g.y == -100 && g.h == 200 && g.src_h == unset, "unknown content size must keep full bounds");

    require_cond(!wl_plane_geometry(scrolled, {0.0f, 0.0f, 0.0f, 0.0f}, 400, 1000, 1.0f).visible, "empty clip must hide");
    require_cond(!wl_plane_geometry(scrolled, {0.0f, 150.0f, 200.0f, 400.0f}, 400, 1000, 1.0f).visible, "disjoint clip must hide");

    // The compositor kills the connection if the crop leaves the buffer.
    for (uint32_t content : {1u, 2u, 3u, 7u, 1080u, 8191u}) {
        for (float top = 0.0f; top < 333.0f; top += 1.7f) {
            const float bottom = std::min(333.0f, top + 1.0f + top * 0.31f);
            g = wl_plane_geometry({0.0f, 0.0f, 333.0f, 333.0f}, {0.0f, top, 333.0f, bottom}, content, content, 1.5f);
            if (!g.visible || g.src_h == unset) continue;
            require_cond(
                g.src_x >= 0 && g.src_y >= 0 && g.src_w > 0 && g.src_h > 0 &&
                g.src_x + g.src_w <= wl_fixed_from_int(static_cast<int>(content)) &&
                g.src_y + g.src_h <= wl_fixed_from_int(static_cast<int>(content)),
                "crop left the buffer"
            );
        }
    }
}

int main() {
    test_modifiers_do_not_change_key_identity();
    test_virtual_keyboard_symbols_win_over_key_codes();
    test_keypad_follows_numlock();
    test_utf_conversion();
    test_ime_edits();
    test_ime_focus_and_sessions();
    test_ime_password();
    test_ime_serials();
    test_ime_reset();
    test_ime_cursor_rect();
    test_plane_geometry();
    std::printf("wl_keymap_test: PASS\n");
    return 0;
}
