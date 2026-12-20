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

// ---- XKB keysym -> unified virtual key (matching Win32InputTranslator.kt) ----

inline int32_t wl_xkb_keysym_to_vk(xkb_keysym_t sym, int32_t& out_loc) {
    out_loc = DCOMP_KEY_LOC_STANDARD;
    if (sym >= XKB_KEY_a && sym <= XKB_KEY_z) return static_cast<int32_t>('A' + (sym - XKB_KEY_a));
    if (sym >= XKB_KEY_A && sym <= XKB_KEY_Z) return static_cast<int32_t>('A' + (sym - XKB_KEY_A));
    if (sym >= XKB_KEY_0 && sym <= XKB_KEY_9) return static_cast<int32_t>('0' + (sym - XKB_KEY_0));
    if (sym >= XKB_KEY_F1 && sym <= XKB_KEY_F24) return static_cast<int32_t>(0x70 + (sym - XKB_KEY_F1));
    if (sym >= XKB_KEY_KP_0 && sym <= XKB_KEY_KP_9) {
        out_loc = DCOMP_KEY_LOC_NUMPAD;
        return static_cast<int32_t>(0x60 + (sym - XKB_KEY_KP_0));
    }

    switch (sym) {
        case XKB_KEY_BackSpace: return 0x08;
        case XKB_KEY_Tab:
        case XKB_KEY_ISO_Left_Tab: return 0x09;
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
        case XKB_KEY_Page_Up: return 0x21;
        case XKB_KEY_Page_Down: return 0x22;
        case XKB_KEY_End: return 0x23;
        case XKB_KEY_Home: return 0x24;
        case XKB_KEY_Left: return 0x25;
        case XKB_KEY_Up: return 0x26;
        case XKB_KEY_Right: return 0x27;
        case XKB_KEY_Down: return 0x28;
        case XKB_KEY_Print: return 0x2C;
        case XKB_KEY_Insert: return 0x2D;
        case XKB_KEY_Delete: return 0x2E;
        case XKB_KEY_Help: return 0x2F;
        case XKB_KEY_KP_Multiply: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6A;
        case XKB_KEY_KP_Add: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6B;
        case XKB_KEY_KP_Separator: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6C;
        case XKB_KEY_KP_Subtract: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6D;
        case XKB_KEY_KP_Decimal: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6E;
        case XKB_KEY_KP_Divide: out_loc = DCOMP_KEY_LOC_NUMPAD; return 0x6F;
        case XKB_KEY_Num_Lock: return 0x90;
        case XKB_KEY_Scroll_Lock: return 0x91;
        case XKB_KEY_semicolon:
        case XKB_KEY_colon: return 0xBA;
        case XKB_KEY_equal:
        case XKB_KEY_plus: return 0xBB;
        case XKB_KEY_comma:
        case XKB_KEY_less: return 0xBC;
        case XKB_KEY_minus:
        case XKB_KEY_underscore: return 0xBD;
        case XKB_KEY_period:
        case XKB_KEY_greater: return 0xBE;
        case XKB_KEY_slash:
        case XKB_KEY_question: return 0xBF;
        case XKB_KEY_grave:
        case XKB_KEY_asciitilde: return 0xC0;
        case XKB_KEY_bracketleft:
        case XKB_KEY_braceleft: return 0xDB;
        case XKB_KEY_backslash:
        case XKB_KEY_bar: return 0xDC;
        case XKB_KEY_bracketright:
        case XKB_KEY_braceright: return 0xDD;
        case XKB_KEY_apostrophe:
        case XKB_KEY_quotedbl: return 0xDE;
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

// Cache key identity (vk, loc) per pressed evdev key so releasing a modifier like AltGr before
// the main key delivers a matching KeyUp identity (e.g. AltGr+8 down -> LeftBracket, release -> LeftBracket).
inline void wl_resolve_xkb_key_identity(
    xkb_state* st,
    std::unordered_map<uint32_t, WlPressedKey>& pressed_keys,
    uint32_t evdev_key,
    bool down,
    bool is_repeat,
    xkb_keysym_t& out_sym,
    int32_t& out_vk,
    int32_t& out_loc
) {
    const xkb_keycode_t kc = evdev_key + 8u;
    out_sym = xkb_state_key_get_one_sym(st, kc);
    out_loc = DCOMP_KEY_LOC_STANDARD;
    out_vk = 0;

    if (!down) {
        auto it = pressed_keys.find(evdev_key);
        if (it != pressed_keys.end()) {
            out_vk = it->second.vk;
            out_loc = it->second.loc;
            pressed_keys.erase(it);
        } else {
            out_vk = wl_xkb_keysym_to_vk(out_sym, out_loc);
            if (out_vk == 0) out_vk = wl_evdev_key_to_us_vk(evdev_key);
        }
    } else if (is_repeat) {
        auto it = pressed_keys.find(evdev_key);
        if (it != pressed_keys.end()) {
            out_vk = it->second.vk;
            out_loc = it->second.loc;
        } else {
            out_vk = wl_xkb_keysym_to_vk(out_sym, out_loc);
            if (out_vk == 0) out_vk = wl_evdev_key_to_us_vk(evdev_key);
            pressed_keys[evdev_key] = WlPressedKey{out_vk, out_loc};
        }
    } else {
        out_vk = wl_xkb_keysym_to_vk(out_sym, out_loc);
        if (out_vk == 0) out_vk = wl_evdev_key_to_us_vk(evdev_key);
        pressed_keys[evdev_key] = WlPressedKey{out_vk, out_loc};
    }
}
