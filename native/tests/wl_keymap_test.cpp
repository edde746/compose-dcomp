#include "wl_keymap.h"
#include "wl_ime_utf.h"
#include "wl_ime_state.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

static void require_cond(bool cond, const char* msg) {
    if (!cond) {
        std::fprintf(stderr, "wl_keymap_test FAILED: %s\n", msg);
        std::exit(1);
    }
}

struct RecordedUpdate {
    uint32_t flags{0};
    uint64_t session_id{0};
    std::vector<uint16_t> commit_u16;
    std::vector<uint16_t> preedit_u16;
    uint32_t delete_before_u16{0};
    uint32_t delete_after_u16{0};
    int32_t preedit_cstart{-1};
    int32_t preedit_cend{-1};
};

struct FakeWlProtocol {
    std::vector<std::string> log;
    std::vector<std::string> surrounding_sent;
    std::vector<uint32_t> causes_sent;
    std::vector<std::pair<uint32_t, uint32_t>> content_types_sent;
    std::vector<RecordedUpdate> updates;
    uint32_t commit_count{0};
    uint32_t enable_count{0};
    uint32_t disable_count{0};

    // Optional re-entrant callback invoked on emit_update (simulates Kotlin pushing state synchronously)
    void (*on_update_hook)(FakeWlProtocol* self, const RecordedUpdate& upd){nullptr};

    WlImeProtocolOps ops() {
        WlImeProtocolOps o{};
        o.ctx = this;
        o.enable = [](void* c) {
            auto* s = static_cast<FakeWlProtocol*>(c);
            s->enable_count++;
            s->log.push_back("enable");
        };
        o.disable = [](void* c) {
            auto* s = static_cast<FakeWlProtocol*>(c);
            s->disable_count++;
            s->log.push_back("disable");
        };
        o.set_content_type = [](void* c, uint32_t hint, uint32_t purpose) {
            auto* s = static_cast<FakeWlProtocol*>(c);
            s->content_types_sent.push_back({hint, purpose});
            s->log.push_back("content_type");
        };
        o.set_cursor_rectangle = [](void* c, int32_t, int32_t, int32_t, int32_t) {
            auto* s = static_cast<FakeWlProtocol*>(c);
            s->log.push_back("cursor_rect");
        };
        o.set_surrounding_text = [](void* c, const char* utf8, int32_t cur, int32_t anc) {
            auto* s = static_cast<FakeWlProtocol*>(c);
            std::string entry = std::string(utf8 ? utf8 : "") + "@" + std::to_string(cur) + ":" + std::to_string(anc);
            s->surrounding_sent.push_back(entry);
            s->log.push_back("surrounding:" + entry);
        };
        o.set_text_change_cause = [](void* c, uint32_t cause) {
            auto* s = static_cast<FakeWlProtocol*>(c);
            s->causes_sent.push_back(cause);
            s->log.push_back(cause == ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD ? "cause:IME" : "cause:OTHER");
        };
        o.commit = [](void* c) {
            auto* s = static_cast<FakeWlProtocol*>(c);
            s->commit_count++;
            s->log.push_back("commit#" + std::to_string(s->commit_count));
        };
        o.flush = [](void*) {};
        o.emit_update = [](void* c, const DcompImeUpdate& u) {
            auto* s = static_cast<FakeWlProtocol*>(c);
            RecordedUpdate rec{};
            rec.flags = u.flags;
            rec.session_id = u.session_id;
            rec.delete_before_u16 = u.delete_before_u16;
            rec.delete_after_u16 = u.delete_after_u16;
            rec.preedit_cstart = u.preedit_cursor_start;
            rec.preedit_cend = u.preedit_cursor_end;
            if (u.commit_utf16 && u.commit_len > 0) {
                rec.commit_u16.assign(u.commit_utf16, u.commit_utf16 + u.commit_len);
            }
            if (u.preedit_utf16 && u.preedit_len > 0) {
                rec.preedit_u16.assign(u.preedit_utf16, u.preedit_utf16 + u.preedit_len);
            }
            s->updates.push_back(rec);
            if (s->on_update_hook) {
                s->on_update_hook(s, rec);
            }
        };
        return o;
    }
};

static DcompImeState make_state(
    bool enabled,
    uint64_t sid,
    int32_t purpose,
    const std::vector<uint16_t>* surrounding = nullptr,
    int32_t cur = 0,
    int32_t anc = 0,
    bool from_ime = false,
    bool has_rect = false,
    int32_t rx = 10,
    int32_t ry = 20
) {
    DcompImeState st{};
    st.struct_size = sizeof(st);
    st.flags = enabled ? DCOMP_IME_STATE_ENABLED : 0u;
    if (has_rect) {
        st.flags |= DCOMP_IME_STATE_HAS_CURSOR_RECT;
        st.cursor_x_px = rx;
        st.cursor_y_px = ry;
        st.cursor_w_px = 2;
        st.cursor_h_px = 20;
    }
    if (surrounding) {
        st.flags |= DCOMP_IME_STATE_HAS_SURROUNDING;
        st.surrounding_utf16 = surrounding->empty() ? nullptr : surrounding->data();
        st.surrounding_len = static_cast<uint32_t>(surrounding->size());
        st.surrounding_cursor = cur;
        st.surrounding_anchor = anc;
    }
    if (from_ime) {
        st.flags |= DCOMP_IME_STATE_FROM_IME;
    }
    st.session_id = sid;
    st.purpose = purpose;
    return st;
}

static void test_wl_ime_state_machine() {
    // A. Multi-event atomic composition & a[漢]b min/max deletion
    {
        FakeWlProtocol proto;
        WlImeStateMachine sm;
        const WlImeProtocolOps ops = proto.ops();
        sm.on_enter(ops, 1.0f);
        require_cond(proto.commit_count == 0, "on_enter while disabled must not commit");

        // Text "a漢b" with selection [1, 2] ("漢"), cursor=2 (after 漢), anchor=1 (before 漢)
        const std::vector<uint16_t> txt = {'a', 0x6F22, 'b'};
        sm.on_set_state(ops, make_state(true, 1, DCOMP_IME_PURPOSE_NORMAL, &txt, 2, 1, false, true, 100, 50), 1.0f);
        require_cond(proto.enable_count == 1 && proto.commit_count == 1, "initial editor enable must issue exactly 1 commit");
        require_cond(sm.commit_serial == 1 && sm.session_enable_serial == 1, "initial serials mismatch");
        require_cond(proto.surrounding_sent.size() == 1 && proto.surrounding_sent[0] == "a\xE6\xBC\xA2" "b@4:1",
                     "a[漢]b surrounding wire encoding mismatch");
        require_cond(proto.causes_sent.size() == 1 && proto.causes_sent[0] == ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER,
                     "initial surrounding cause must be ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER");

        // Compositor sends delete(before=1 byte='a', after=0) + commit("X") + preedit("か", 3, 3) + done(serial=1)
        sm.on_delete_surrounding(1, 0);
        sm.on_commit_string("X");
        sm.on_preedit("\xE3\x81\x8B", 3, 3);
        sm.on_done(ops, 1, 1.0f);

        require_cond(proto.updates.size() == 1, "atomic batch must emit exactly 1 DcompImeUpdate");
        const auto& u = proto.updates[0];
        require_cond(u.session_id == 1, "update session_id mismatch");
        require_cond((u.flags & DCOMP_IME_FLAG_DELETE_SURROUND) != 0, "DELETE_SURROUND flag missing");
        require_cond(u.delete_before_u16 == 1 && u.delete_after_u16 == 0, "a[漢]b delete before must be 1 ('a'), not 漢");
        require_cond((u.flags & DCOMP_IME_FLAG_COMMIT) != 0 && u.commit_u16.size() == 1 && u.commit_u16[0] == 'X',
                     "COMMIT 'X' mismatch");
        require_cond((u.flags & DCOMP_IME_FLAG_PREEDIT) != 0 && u.preedit_u16.size() == 1 && u.preedit_u16[0] == 0x304B,
                     "PREEDIT 'か' mismatch");
        require_cond((u.flags & DCOMP_IME_FLAG_PREEDIT_CURSOR) != 0 && u.preedit_cstart == 1 && u.preedit_cend == 1,
                     "PREEDIT cursor mismatch");

        // Subsequent IME-originated surrounding update must report INPUT_METHOD
        const std::vector<uint16_t> post_txt = {'X', 'b'};
        sm.on_set_state(ops, make_state(true, 1, DCOMP_IME_PURPOSE_NORMAL, &post_txt, 1, 1, /*from_ime=*/true), 1.0f);
        require_cond(proto.causes_sent.size() == 2 && proto.causes_sent[1] == ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD,
                     "IME-originated surrounding update must report ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD");

        // Cursor-rect-only incremental update must NOT resend surrounding text with OTHER
        const size_t surr_before_rect = proto.surrounding_sent.size();
        sm.on_set_state(ops, make_state(true, 1, DCOMP_IME_PURPOSE_NORMAL, nullptr, 0, 0, false, true, 140, 50), 1.0f);
        require_cond(proto.surrounding_sent.size() == surr_before_rect,
                     "cursor-rect-only update must not spuriously resend surrounding text");

        // Cancel active composition via empty done -> CLEAR_PREEDIT once; repeat empty done -> 0 updates
        sm.on_done(ops, sm.commit_serial, 1.0f);
        require_cond(proto.updates.size() == 2 && proto.updates[1].flags == DCOMP_IME_FLAG_CLEAR_PREEDIT,
                     "cancelling active composition must emit CLEAR_PREEDIT");
        sm.on_done(ops, sm.commit_serial, 1.0f);
        require_cond(proto.updates.size() == 2, "empty done when not composing must emit 0 updates");
    }

    // B. Password -> Ordinary field isolation & zero password transmission
    {
        FakeWlProtocol proto;
        WlImeStateMachine sm;
        const WlImeProtocolOps ops = proto.ops();
        sm.on_enter(ops, 1.0f);

        // Verify EVERY content_type purpose mapping directly against the generated Wayland protocol enums
        // AND the wire values from text-input-unstable-v3.xml (SENSITIVE_DATA=0x80, PASSWORD=8, etc.).
        {
            uint32_t h = 0, p = 0;
            WlImeStateMachine::map_content_type(DCOMP_IME_PURPOSE_NORMAL, h, p);
            require_cond(h == ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE && h == 0x0u &&
                         p == ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NORMAL && p == 0u,
                         "NORMAL content_type wire mismatch");
            WlImeStateMachine::map_content_type(DCOMP_IME_PURPOSE_NUMBER, h, p);
            require_cond(h == ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE &&
                         p == ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NUMBER && p == 3u,
                         "NUMBER content_type wire mismatch");
            WlImeStateMachine::map_content_type(DCOMP_IME_PURPOSE_PHONE, h, p);
            require_cond(h == ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE &&
                         p == ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PHONE && p == 4u,
                         "PHONE content_type wire mismatch");
            WlImeStateMachine::map_content_type(DCOMP_IME_PURPOSE_URL, h, p);
            require_cond(h == ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE &&
                         p == ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_URL && p == 5u,
                         "URL content_type wire mismatch");
            WlImeStateMachine::map_content_type(DCOMP_IME_PURPOSE_EMAIL, h, p);
            require_cond(h == ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE &&
                         p == ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_EMAIL && p == 6u,
                         "EMAIL content_type wire mismatch");
            WlImeStateMachine::map_content_type(DCOMP_IME_PURPOSE_PASSWORD, h, p);
            require_cond(h == ZWP_TEXT_INPUT_V3_CONTENT_HINT_SENSITIVE_DATA && h == 0x80u &&
                         p == ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PASSWORD && p == 8u,
                         "PASSWORD content_type wire mismatch");
        }

        const std::vector<uint16_t> secret = {'S', 'e', 'c', 'r', 'e', 't', '!'};
        sm.on_set_state(ops, make_state(true, 10, DCOMP_IME_PURPOSE_PASSWORD, &secret, 7, 7, false, true, 10, 10), 1.0f);
        require_cond(proto.surrounding_sent.empty(), "password field must NEVER send surrounding text");
        require_cond(proto.content_types_sent.size() == 1 &&
                     proto.content_types_sent[0].first == ZWP_TEXT_INPUT_V3_CONTENT_HINT_SENSITIVE_DATA &&
                     proto.content_types_sent[0].first == 0x80u &&
                     proto.content_types_sent[0].second == ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PASSWORD &&
                     proto.content_types_sent[0].second == 8u,
                     "password field content_type mismatch");
        require_cond(!sm.has_surrounding && sm.surrounding_utf8.empty(), "password state must never cache surrounding text");

        // Switch from password field (sid 10) to ordinary field (sid 11)
        const std::vector<uint16_t> ord = {'o', 'k'};
        sm.on_set_state(ops, make_state(true, 11, DCOMP_IME_PURPOSE_NORMAL, &ord, 2, 2, false, true, 20, 40), 1.0f);
        require_cond(proto.disable_count == 1, "switching from password to ordinary must disable prior editor");
        require_cond(proto.surrounding_sent.size() == 1 && proto.surrounding_sent[0] == "ok@2:2",
                     "ordinary field after password must send only its own text");
        for (const auto& s : proto.surrounding_sent) {
            require_cond(s.find("Secret") == std::string::npos, "password text leaked across fields");
        }
    }

    // C. Stale earlier-editor batch dropped & disable clears pending events
    {
        FakeWlProtocol proto;
        WlImeStateMachine sm;
        const WlImeProtocolOps ops = proto.ops();
        sm.on_enter(ops, 1.0f);

        const std::vector<uint16_t> f1 = {'1'};
        sm.on_set_state(ops, make_state(true, 1, DCOMP_IME_PURPOSE_NORMAL, &f1, 1, 1), 1.0f);
        const uint32_t f1_serial = sm.commit_serial; // 1

        // Buffer a pending edit on editor 1 BEFORE disabling / switching to editor 2
        sm.on_commit_string("buffered_from_1");
        const std::vector<uint16_t> f2 = {'2'};
        sm.on_set_state(ops, make_state(true, 2, DCOMP_IME_PURPOSE_NORMAL, &f2, 1, 1), 1.0f);
        // Editor 1 disabled (commit 2), Editor 2 enabled (commit 3)
        require_cond(sm.session_enable_serial == 3 && sm.commit_serial == 3, "editor 2 enable serial mismatch");

        // Stale done(serial=1) from editor 1 arrives AFTER editor 2 is enabled -> MUST BE DROPPED
        sm.on_commit_string("late_from_1");
        sm.on_done(ops, f1_serial, 1.0f);
        require_cond(proto.updates.empty(), "stale earlier-editor done(serial) was not dropped");

        // Valid done(serial=3) for editor 2 with no new pending edits -> must NOT apply buffered_from_1
        sm.on_done(ops, sm.commit_serial, 1.0f);
        require_cond(proto.updates.empty(), "buffered pending edit from editor 1 leaked into editor 2");

        // Disable while pending edit buffered -> must clear pending
        sm.on_commit_string("pending_before_disable");
        sm.on_set_state(ops, make_state(false, 0, DCOMP_IME_PURPOSE_NORMAL), 1.0f);
        sm.on_done(ops, sm.commit_serial, 1.0f);
        require_cond(proto.updates.empty(), "pending edit survived disable");
    }

    // D. Same-session serial mismatch: apply edit, defer outbound state until matching done
    {
        FakeWlProtocol proto;
        WlImeStateMachine sm;
        const WlImeProtocolOps ops = proto.ops();
        sm.on_enter(ops, 1.0f);

        const std::vector<uint16_t> t0 = {'a'};
        sm.on_set_state(ops, make_state(true, 7, DCOMP_IME_PURPOSE_NORMAL, &t0, 1, 1), 1.0f); // serial 1 (enable)
        const std::vector<uint16_t> t1 = {'a', 'b'};
        sm.on_set_state(ops, make_state(true, 7, DCOMP_IME_PURPOSE_NORMAL, &t1, 2, 2), 1.0f); // serial 2
        require_cond(sm.session_enable_serial == 1 && sm.commit_serial == 2, "setup serials mismatch");

        // Compositor sends commit("c") with serial 1 (same session >= 1, but != commit_serial 2)
        sm.on_commit_string("c");
        sm.on_done(ops, 1, 1.0f);
        require_cond(proto.updates.size() == 1 && proto.updates[0].commit_u16.size() == 1 && proto.updates[0].commit_u16[0] == 'c',
                     "same-session serial mismatch must still apply edit");
        require_cond(sm.defer_outbound_until_matching_done, "must defer outbound state until matching done");

        // App publishes post-edit surrounding text -> MUST BE DEFERRED (commit_count stays 2)
        const std::vector<uint16_t> t2 = {'a', 'b', 'c'};
        sm.on_set_state(ops, make_state(true, 7, DCOMP_IME_PURPOSE_NORMAL, &t2, 3, 3, /*from_ime=*/true), 1.0f);
        require_cond(proto.commit_count == 2, "outbound commit must be deferred on serial mismatch");

        // Matching done(serial=2) arrives -> deferred outbound state flushes with INPUT_METHOD!
        sm.on_done(ops, 2, 1.0f);
        require_cond(!sm.defer_outbound_until_matching_done, "matching done must clear deferral");
        require_cond(proto.commit_count == 3, "matching done must flush deferred outbound state");
        require_cond(proto.surrounding_sent.back() == "abc@3:3", "deferred surrounding text mismatch");
        require_cond(proto.causes_sent.back() == ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD,
                     "deferred cause must remain ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD");
    }
}

int main() {
    xkb_context* ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    require_cond(ctx != nullptr, "xkb_context_new failed");

    // Compile a real German (de) layout where AltGr + 8 -> '[' (bracketleft) and AltGr + 9 -> ']' (bracketright).
    xkb_rule_names names{};
    names.rules = "evdev";
    names.model = "pc105";
    names.layout = "de";
    xkb_keymap* km = xkb_keymap_new_from_names(ctx, &names, XKB_KEYMAP_COMPILE_NO_FLAGS);
    require_cond(km != nullptr, "xkb_keymap_new_from_names(de) failed");

    xkb_state* st = xkb_state_new(km);
    require_cond(st != nullptr, "xkb_state_new failed");

    std::unordered_map<uint32_t, WlPressedKey> pressed;

    // 1. Press AltGr (KEY_RIGHTALT -> ISO_Level3_Shift -> Mod5)
    xkb_state_update_key(st, KEY_RIGHTALT + 8u, XKB_KEY_DOWN);
    const uint32_t mods_altgr = wl_query_xkb_modifiers(st);
    require_cond((mods_altgr & DCOMP_MOD_ALT_GRAPH) != 0, "AltGr did not activate DCOMP_MOD_ALT_GRAPH");

    // 2. Press KEY_8 while AltGr is held -> must yield LeftBracket (0xDB) and UTF-32 '['
    xkb_keysym_t sym_down = XKB_KEY_NoSymbol;
    int32_t vk_down = 0;
    int32_t loc_down = 0;
    wl_resolve_xkb_key_identity(st, pressed, KEY_8, true, false, sym_down, vk_down, loc_down);
    const uint32_t cp_down = xkb_state_key_get_utf32(st, KEY_8 + 8u);
    require_cond(sym_down == XKB_KEY_bracketleft, "German AltGr+8 keysym was not XKB_KEY_bracketleft");
    require_cond(vk_down == 0xDB, "German AltGr+8 KeyDown VK was not LeftBracket (0xDB)");
    require_cond(cp_down == static_cast<uint32_t>('['), "German AltGr+8 KeyDown codepoint was not '['");

    // 3. Repeat KEY_8 after AltGr is released -> cached identity stays LeftBracket (0xDB)
    xkb_state_update_key(st, KEY_RIGHTALT + 8u, XKB_KEY_UP);
    require_cond((wl_query_xkb_modifiers(st) & DCOMP_MOD_ALT_GRAPH) == 0, "AltGr did not clear on release");

    xkb_keysym_t sym_rep = XKB_KEY_NoSymbol;
    int32_t vk_rep = 0;
    int32_t loc_rep = 0;
    wl_resolve_xkb_key_identity(st, pressed, KEY_8, true, true, sym_rep, vk_rep, loc_rep);
    require_cond(sym_rep == XKB_KEY_8, "Unmodified KEY_8 keysym should now be XKB_KEY_8");
    require_cond(vk_rep == 0xDB, "Repeated KEY_8 after AltGr release lost cached LeftBracket identity");

    // 4. Release KEY_8 after AltGr was already released -> KeyUp MUST still deliver LeftBracket (0xDB), NOT '8'!
    xkb_keysym_t sym_up = XKB_KEY_NoSymbol;
    int32_t vk_up = 0;
    int32_t loc_up = 0;
    wl_resolve_xkb_key_identity(st, pressed, KEY_8, false, false, sym_up, vk_up, loc_up);
    require_cond(vk_up == 0xDB, "KEY_8 KeyUp after AltGr release did not preserve LeftBracket (0xDB)");
    require_cond(loc_up == loc_down, "KEY_8 KeyUp location changed");
    require_cond(pressed.empty(), "pressed_keys cache was not cleared on release");

    // 5. Fresh unmodified KEY_8 press -> now yields '8' cleanly
    xkb_keysym_t sym_plain = XKB_KEY_NoSymbol;
    int32_t vk_plain = 0;
    int32_t loc_plain = 0;
    wl_resolve_xkb_key_identity(st, pressed, KEY_8, true, false, sym_plain, vk_plain, loc_plain);
    require_cond(vk_plain == '8', "Unmodified KEY_8 KeyDown did not return '8'");
    require_cond(xkb_state_key_get_utf32(st, KEY_8 + 8u) == static_cast<uint32_t>('8'), "Unmodified KEY_8 UTF-32 was not '8'");

    // 6. Remote / media keys
    int32_t media_loc = 0;
    require_cond(wl_xkb_keysym_to_vk(XKB_KEY_XF86Back, media_loc) == 0xA6, "XF86Back mismatch");
    require_cond(wl_xkb_keysym_to_vk(XKB_KEY_XF86Forward, media_loc) == 0xA7, "XF86Forward mismatch");
    require_cond(wl_xkb_keysym_to_vk(XKB_KEY_XF86AudioPlay, media_loc) == 0xB3, "XF86AudioPlay mismatch");
    require_cond(wl_evdev_key_to_us_vk(KEY_BACK) == 0xA6, "evdev KEY_BACK mismatch");
    require_cond(wl_evdev_key_to_us_vk(KEY_VOLUMEUP) == 0xAF, "evdev KEY_VOLUMEUP mismatch");

    xkb_state_unref(st);
    xkb_keymap_unref(km);
    xkb_context_unref(ctx);

    // 7. Wayland zwp_text_input_v3 UTF-8 <-> UTF-16 offset & surrounding-text conversion (CJK, surrogate pairs,
    //    invalid lone surrogates, and embedded NUL sanitization before wire offset computation)
    {
        const std::string utf8 = "A\xE6\x97\xA5\xE6\x9C\xAC\xF0\xA0\x80\x80Z";
        require_cond(utf8.size() == 12u, "test UTF-8 string length mismatch");
        require_cond(wl_utf8_byte_offset_to_utf16(utf8, -1) == -1, "negative byte offset should return -1");
        require_cond(wl_utf8_byte_offset_to_utf16(utf8, 0) == 0, "offset 0 mismatch");
        require_cond(wl_utf8_byte_offset_to_utf16(utf8, 1) == 1, "after 'A' mismatch");
        require_cond(wl_utf8_byte_offset_to_utf16(utf8, 4) == 2, "after '日' mismatch");
        require_cond(wl_utf8_byte_offset_to_utf16(utf8, 7) == 3, "after '本' mismatch");
        require_cond(wl_utf8_byte_offset_to_utf16(utf8, 9) == 3, "mid-4-byte char should clamp before surrogate pair");
        require_cond(wl_utf8_byte_offset_to_utf16(utf8, 11) == 5, "after U+20000 surrogate pair mismatch");
        require_cond(wl_utf8_byte_offset_to_utf16(utf8, 12) == 6, "end of string mismatch");

        require_cond(wl_utf8_slice_utf16_len(utf8, 7, 11) == 2, "4-byte CJK Ext B slice should be 2 UTF-16 units");
        require_cond(wl_utf8_slice_utf16_len(utf8, 1, 7) == 2, "6-byte BMP CJK slice should be 2 UTF-16 units");

        const std::vector<uint16_t> u16 = {'A', 0x65E5, 0x672C, 0xD840, 0xDC00, 'Z'};
        std::string out_utf8;
        int32_t cur_b = -1, anc_b = -1;
        wl_encode_surrounding_utf8(u16.data(), static_cast<uint32_t>(u16.size()), 5, 3, 64, out_utf8, cur_b, anc_b);
        require_cond(out_utf8 == utf8, "full surrounding UTF-8 encode mismatch");
        require_cond(cur_b == 11 && anc_b == 7, "full surrounding UTF-8 byte offsets mismatch");

        wl_encode_surrounding_utf8(u16.data(), static_cast<uint32_t>(u16.size()), 5, 3, 7, out_utf8, cur_b, anc_b);
        require_cond(out_utf8.size() <= 7u && !out_utf8.empty(), "clamped surrounding UTF-8 exceeded max_bytes");
        require_cond((static_cast<uint8_t>(out_utf8[0]) & 0xC0u) != 0x80u, "clamped UTF-8 starts on continuation byte");
        require_cond(cur_b >= 0 && cur_b <= static_cast<int32_t>(out_utf8.size()), "clamped cursor byte out of bounds");
        require_cond(anc_b >= 0 && anc_b <= static_cast<int32_t>(out_utf8.size()), "clamped anchor byte out of bounds");

        // Lone high surrogate (0xD800), embedded NUL (0x0000), and lone low surrogate (0xDC00) must all be
        // sanitized to U+FFFD (3 UTF-8 bytes each) BEFORE computing wire cursor/anchor offsets.
        // Input: ['a', 0xD800, 0x0000, 0xDC00, 'b'] -> "a\xEF\xBF\xBD\xEF\xBF\xBD\xEF\xBF\xBDb" (11 bytes)
        // anchor=1 (before lone high -> byte 1), cursor=4 (before 'b' -> byte 10)
        const std::vector<uint16_t> bad = {'a', 0xD800, 0x0000, 0xDC00, 'b'};
        wl_encode_surrounding_utf8(bad.data(), static_cast<uint32_t>(bad.size()), 4, 1, 64, out_utf8, cur_b, anc_b);
        require_cond(out_utf8 == std::string("a\xEF\xBF\xBD\xEF\xBF\xBD\xEF\xBF\xBD" "b"), "sanitized UTF-8 mismatch");
        require_cond(out_utf8.find('\0') == std::string::npos, "embedded NUL survived sanitization");
        require_cond(anc_b == 1 && cur_b == 10, "sanitized wire offsets mismatch");

        // Round-trip through unified wl_utf16_to_utf8 / wl_utf8_to_utf16
        require_cond(wl_utf16_to_utf8(u16.data(), static_cast<int32_t>(u16.size())) == utf8, "wl_utf16_to_utf8 mismatch");
        require_cond(wl_utf8_to_utf16(utf8) == u16, "wl_utf8_to_utf16 mismatch");
    }

    // 8. Wayland zwp_text_input_v3 state machine (sessions, serials, passwords, atomic batches)
    test_wl_ime_state_machine();

    std::printf("wl_keymap_test: PASS (AltGr+8 + media keys + unified UTF codec + Wayland IME state machine)\n");
    return 0;
}
