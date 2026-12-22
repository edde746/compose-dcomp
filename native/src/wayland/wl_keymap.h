#pragma once

#include "dcomp_host.h"

#include <linux/input-event-codes.h>
#include <xkbcommon/xkbcommon.h>

#include <cstdint>
#include <unordered_map>

struct WlPressedKey {
    int32_t vk{0};
    int32_t loc{DCOMP_KEY_LOC_STANDARD};
};

// Maps a key's unmodified keysym (keypad keys: the NumLock-dependent one) to the unified virtual key codes
// understood by Win32InputTranslator.kt.
inline int32_t wl_xkb_keysym_to_vk(xkb_keysym_t sym, int32_t& out_loc) {
    out_loc = DCOMP_KEY_LOC_STANDARD;
    if (sym >= XKB_KEY_a && sym <= XKB_KEY_z) return static_cast<int32_t>('A' + (sym - XKB_KEY_a));
    if (sym >= XKB_KEY_A && sym <= XKB_KEY_Z) return static_cast<int32_t>(sym); // virtual keyboards: one symbol per key
    if (sym >= XKB_KEY_0 && sym <= XKB_KEY_9) return static_cast<int32_t>('0' + (sym - XKB_KEY_0));
    if (sym >= XKB_KEY_F1 && sym <= XKB_KEY_F24) return static_cast<int32_t>(0x70 + (sym - XKB_KEY_F1));
    if (sym >= XKB_KEY_KP_0 && sym <= XKB_KEY_KP_9) {
        out_loc = DCOMP_KEY_LOC_NUMPAD;
        return static_cast<int32_t>(0x60 + (sym - XKB_KEY_KP_0));
    }

    switch (sym) {
        case XKB_KEY_BackSpace: return 0x08;
        case XKB_KEY_Tab: return 0x09;
        case XKB_KEY_Return: return 0x0D;
        case XKB_KEY_KP_Enter: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x0D;
        case XKB_KEY_Shift_L: out_loc = DCOMP_KEY_LOC_LEFT; return 0xA0;
        case XKB_KEY_Shift_R: out_loc = DCOMP_KEY_LOC_RIGHT; return 0xA1;
        case XKB_KEY_Control_L: out_loc = DCOMP_KEY_LOC_LEFT; return 0xA2;
        case XKB_KEY_Control_R: out_loc = DCOMP_KEY_LOC_RIGHT; return 0xA3;
        case XKB_KEY_Alt_L: out_loc = DCOMP_KEY_LOC_LEFT; return 0xA4;
        case XKB_KEY_Alt_R:
        case XKB_KEY_ISO_Level3_Shift: out_loc = DCOMP_KEY_LOC_RIGHT; return 0xA5;
        case XKB_KEY_Super_L: out_loc = DCOMP_KEY_LOC_LEFT; return 0x5B;
        case XKB_KEY_Super_R: out_loc = DCOMP_KEY_LOC_RIGHT; return 0x5C;
        case XKB_KEY_Menu: return 0x5D;
        case XKB_KEY_Pause: return 0x13;
        case XKB_KEY_Caps_Lock: return 0x14;
        case XKB_KEY_Escape: return 0x1B;
        case XKB_KEY_space:
        case XKB_KEY_KP_Space: return 0x20;
        case XKB_KEY_Page_Up:
        case XKB_KEY_KP_Page_Up: return 0x21;
        case XKB_KEY_Page_Down:
        case XKB_KEY_KP_Page_Down: return 0x22;
        case XKB_KEY_End:
        case XKB_KEY_KP_End: return 0x23;
        case XKB_KEY_Home:
        case XKB_KEY_KP_Home: return 0x24;
        case XKB_KEY_Left:
        case XKB_KEY_KP_Left: return 0x25;
        case XKB_KEY_Up:
        case XKB_KEY_KP_Up: return 0x26;
        case XKB_KEY_Right:
        case XKB_KEY_KP_Right: return 0x27;
        case XKB_KEY_Down:
        case XKB_KEY_KP_Down: return 0x28;
        case XKB_KEY_Print: return 0x2C;
        case XKB_KEY_Insert:
        case XKB_KEY_KP_Insert: return 0x2D;
        case XKB_KEY_Delete:
        case XKB_KEY_KP_Delete: return 0x2E;
        case XKB_KEY_Help: return 0x2F;
        case XKB_KEY_KP_Multiply: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6A;
        case XKB_KEY_KP_Add: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6B;
        case XKB_KEY_KP_Separator: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6C;
        case XKB_KEY_KP_Subtract: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6D;
        case XKB_KEY_KP_Decimal: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6E;
        case XKB_KEY_KP_Divide: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6F;
        case XKB_KEY_Num_Lock: return 0x90;
        case XKB_KEY_Scroll_Lock: return 0x91;
        case XKB_KEY_semicolon: return 0xBA;
        case XKB_KEY_equal:
        case XKB_KEY_plus: return 0xBB;
        case XKB_KEY_comma: return 0xBC;
        case XKB_KEY_minus: return 0xBD;
        case XKB_KEY_period: return 0xBE;
        case XKB_KEY_slash: return 0xBF;
        case XKB_KEY_grave: return 0xC0;
        case XKB_KEY_bracketleft: return 0xDB;
        case XKB_KEY_backslash: return 0xDC;
        case XKB_KEY_bracketright: return 0xDD;
        case XKB_KEY_apostrophe: return 0xDE;
        // Browser, remote & media/volume keys (matching Win32 VK codes + extended media codes)
        case XKB_KEY_XF86Back: return 0xA6;
        case XKB_KEY_XF86Forward: return 0xA7;
        case XKB_KEY_XF86Refresh:
        case XKB_KEY_XF86Reload: return 0xA8;
        case XKB_KEY_XF86AudioMute: return 0xAD;
        case XKB_KEY_XF86AudioLowerVolume: return 0xAE;
        case XKB_KEY_XF86AudioRaiseVolume: return 0xAF;
        case XKB_KEY_XF86AudioNext: return 0xB0;
        case XKB_KEY_XF86AudioPrev: return 0xB1;
        case XKB_KEY_XF86AudioStop: return 0xB2;
        case XKB_KEY_XF86AudioPlay:
        case XKB_KEY_XF86AudioPause: return 0xB3;
        case XKB_KEY_XF86AudioRewind: return 0x1001;
        case XKB_KEY_XF86AudioForward: return 0x1002;
        default: return 0;
    }
}

// Physical US-layout evdev fallback so Ctrl+C/V/A, Ctrl+digits, and remote/media keys keep working
inline int32_t wl_evdev_key_to_us_vk(uint32_t key) {
    switch (key) {
        case KEY_A: return 'A'; case KEY_B: return 'B'; case KEY_C: return 'C'; case KEY_D: return 'D';
        case KEY_E: return 'E'; case KEY_F: return 'F'; case KEY_G: return 'G'; case KEY_H: return 'H';
        case KEY_I: return 'I'; case KEY_J: return 'J'; case KEY_K: return 'K'; case KEY_L: return 'L';
        case KEY_M: return 'M'; case KEY_N: return 'N'; case KEY_O: return 'O'; case KEY_P: return 'P';
        case KEY_Q: return 'Q'; case KEY_R: return 'R'; case KEY_S: return 'S'; case KEY_T: return 'T';
        case KEY_U: return 'U'; case KEY_V: return 'V'; case KEY_W: return 'W'; case KEY_X: return 'X';
        case KEY_Y: return 'Y'; case KEY_Z: return 'Z';
        case KEY_0: return '0'; case KEY_1: return '1'; case KEY_2: return '2'; case KEY_3: return '3';
        case KEY_4: return '4'; case KEY_5: return '5'; case KEY_6: return '6'; case KEY_7: return '7';
        case KEY_8: return '8'; case KEY_9: return '9';
        case KEY_MINUS: return 0xBD; case KEY_EQUAL: return 0xBB;
        case KEY_LEFTBRACE: return 0xDB; case KEY_RIGHTBRACE: return 0xDD;
        case KEY_SEMICOLON: return 0xBA; case KEY_APOSTROPHE: return 0xDE;
        case KEY_GRAVE: return 0xC0; case KEY_BACKSLASH: return 0xDC;
        case KEY_102ND: return 0xE2;
        case KEY_COMMA: return 0xBC; case KEY_DOT: return 0xBE; case KEY_SLASH: return 0xBF;
        case KEY_BACK: return 0xA6;
        case KEY_FORWARD: return 0xA7;
        case KEY_REFRESH: return 0xA8;
        case KEY_MUTE: return 0xAD;
        case KEY_VOLUMEDOWN: return 0xAE;
        case KEY_VOLUMEUP: return 0xAF;
        case KEY_NEXTSONG: return 0xB0;
        case KEY_PREVIOUSSONG: return 0xB1;
        case KEY_STOPCD:
        case KEY_STOP: return 0xB2;
        case KEY_PLAYPAUSE:
        case KEY_PLAY:
        case KEY_PAUSECD: return 0xB3;
        case KEY_REWIND: return 0x1001;
        case KEY_FASTFORWARD: return 0x1002;
        default: return 0;
    }
}

inline uint32_t wl_query_xkb_modifiers(xkb_state* st) {
    if (!st) return 0;
    uint32_t m = 0;
    if (xkb_state_mod_name_is_active(st, XKB_MOD_NAME_SHIFT, XKB_STATE_MODS_EFFECTIVE) > 0) m |= DCOMP_MOD_SHIFT;
    if (xkb_state_mod_name_is_active(st, XKB_MOD_NAME_CTRL, XKB_STATE_MODS_EFFECTIVE) > 0) m |= DCOMP_MOD_CTRL;
    if (xkb_state_mod_name_is_active(st, XKB_MOD_NAME_ALT, XKB_STATE_MODS_EFFECTIVE) > 0) m |= DCOMP_MOD_ALT;
    if (xkb_state_mod_name_is_active(st, XKB_MOD_NAME_LOGO, XKB_STATE_MODS_EFFECTIVE) > 0) m |= DCOMP_MOD_META;
    if (xkb_state_mod_name_is_active(st, "Mod5", XKB_STATE_MODS_EFFECTIVE) > 0) m |= DCOMP_MOD_ALT_GRAPH;
    if (xkb_state_mod_name_is_active(st, XKB_MOD_NAME_CAPS, XKB_STATE_MODS_EFFECTIVE) > 0) m |= DCOMP_MOD_CAPS_LOCK;
    if (xkb_state_mod_name_is_active(st, XKB_MOD_NAME_NUM, XKB_STATE_MODS_EFFECTIVE) > 0) m |= DCOMP_MOD_NUM_LOCK;
    return m;
}

// Layouts such as French put symbols on the unshifted digit row and the digits behind Shift. Remapped and virtual
// keyboards use the same key codes for anything, so the code alone does not make a digit key.
inline bool wl_is_shifted_digit_key(xkb_keymap* map, xkb_keycode_t kc, xkb_layout_index_t layout, uint32_t evdev_key) {
    if (evdev_key < KEY_1 || evdev_key > KEY_0) return false;
    const xkb_level_index_t levels = xkb_keymap_num_levels_for_key(map, kc, layout);
    for (xkb_level_index_t level = 1; level < levels; ++level) {
        const xkb_keysym_t* syms = nullptr;
        if (xkb_keymap_key_get_syms_by_level(map, kc, layout, level, &syms) == 1 &&
            syms[0] >= XKB_KEY_0 && syms[0] <= XKB_KEY_9) {
            return true;
        }
    }
    return false;
}

// Identity of the physical key: its unmodified keysym in the active layout, so Shift and AltGr never change which
// key is reported. Only keypad keys follow the modifiers, because NumLock decides between digit and navigation.
inline WlPressedKey wl_lookup_key(xkb_state* st, uint32_t evdev_key) {
    const xkb_keycode_t kc = evdev_key + 8u;
    xkb_keymap* map = xkb_state_get_keymap(st);
    const xkb_layout_index_t layout = xkb_state_key_get_layout(st, kc);
    const xkb_keysym_t* syms = nullptr;
    const int count = xkb_keymap_key_get_syms_by_level(map, kc, layout, 0, &syms);
    xkb_keysym_t sym = count == 1 ? syms[0] : XKB_KEY_NoSymbol;
    if (sym >= XKB_KEY_KP_Home && sym <= XKB_KEY_KP_Delete) {
        sym = xkb_state_key_get_one_sym(st, kc);
    }
    WlPressedKey key;
    const bool is_digit = sym >= XKB_KEY_0 && sym <= XKB_KEY_9;
    if (is_digit || !wl_is_shifted_digit_key(map, kc, layout, evdev_key)) key.vk = wl_xkb_keysym_to_vk(sym, key.loc);
    if (key.vk == 0) key.vk = wl_evdev_key_to_us_vk(evdev_key);
    return key;
}

// A held key keeps the identity it was pressed with, so key-up matches key-down even if NumLock, Shift (keypad)
// or the layout changed in between.
inline WlPressedKey wl_resolve_key(
    xkb_state* st, std::unordered_map<uint32_t, WlPressedKey>& pressed_keys, uint32_t evdev_key, bool down
) {
    const auto it = pressed_keys.find(evdev_key);
    if (it == pressed_keys.end()) {
        const WlPressedKey key = wl_lookup_key(st, evdev_key);
        if (down) pressed_keys.emplace(evdev_key, key);
        return key;
    }
    const WlPressedKey key = it->second;
    if (!down) pressed_keys.erase(it);
    return key;
}
