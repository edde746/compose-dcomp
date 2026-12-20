#include "wl_keymap.h"

#include <cstdio>
#include <cstdlib>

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
    std::printf("wl_keymap_test: PASS (German AltGr+8 down/repeat/up identity preservation + media keys)\n");
    return 0;
}
