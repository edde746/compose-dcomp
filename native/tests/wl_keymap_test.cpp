#include "wl_keymap.h"
#include "wl_ime_utf.h"

#include <cstdio>
#include <cstdlib>
#include <vector>

static void require_cond(bool cond, const char* msg) {
    if (!cond) {
        std::fprintf(stderr, "wl_keymap_test FAILED: %s\n", msg);
        std::exit(1);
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

    // 7. Wayland zwp_text_input_v3 UTF-8 <-> UTF-16 offset & surrounding-text conversion (CJK + surrogate pairs)
    {
        // "A日本\U00020000Z":
        //   'A' (1B, 1 u16), '日' (3B, 1 u16), '本' (3B, 1 u16), U+20000 (4B, 2 u16), 'Z' (1B, 1 u16)
        //   Total: 12 UTF-8 bytes, 6 UTF-16 code units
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

        // Deleting 4 bytes before 'Z' (byte 7..11) deletes 2 UTF-16 code units (U+20000)
        require_cond(wl_utf8_slice_utf16_len(utf8, 7, 11) == 2, "4-byte CJK Ext B slice should be 2 UTF-16 units");
        // Deleting 6 bytes ('日本', byte 1..7) deletes 2 UTF-16 code units
        require_cond(wl_utf8_slice_utf16_len(utf8, 1, 7) == 2, "6-byte BMP CJK slice should be 2 UTF-16 units");

        // Encode UTF-16 surrounding text & clamp to small byte budget on valid UTF-8 boundaries
        const std::vector<uint16_t> u16 = {'A', 0x65E5, 0x672C, 0xD840, 0xDC00, 'Z'};
        std::string out_utf8;
        int32_t cur_b = -1, anc_b = -1;
        wl_encode_surrounding_utf8(u16.data(), static_cast<uint32_t>(u16.size()), 5, 3, 64, out_utf8, cur_b, anc_b);
        require_cond(out_utf8 == utf8, "full surrounding UTF-8 encode mismatch");
        require_cond(cur_b == 11 && anc_b == 7, "full surrounding UTF-8 byte offsets mismatch");

        // Clamped to 7 bytes around cursor=5 (byte 11): must stay <= 7 bytes and never start/end mid-UTF-8 char
        wl_encode_surrounding_utf8(u16.data(), static_cast<uint32_t>(u16.size()), 5, 3, 7, out_utf8, cur_b, anc_b);
        require_cond(out_utf8.size() <= 7u && !out_utf8.empty(), "clamped surrounding UTF-8 exceeded max_bytes");
        require_cond((static_cast<uint8_t>(out_utf8[0]) & 0xC0u) != 0x80u, "clamped UTF-8 starts on continuation byte");
        require_cond(cur_b >= 0 && cur_b <= static_cast<int32_t>(out_utf8.size()), "clamped cursor byte out of bounds");
        require_cond(anc_b >= 0 && anc_b <= static_cast<int32_t>(out_utf8.size()), "clamped anchor byte out of bounds");
    }

    std::printf("wl_keymap_test: PASS (German AltGr+8 identity + media keys + Wayland IME UTF-8/UTF-16)\n");
    return 0;
}
