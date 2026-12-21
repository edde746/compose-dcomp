#include "dcomp_host_internal.h"

#include <algorithm>
#include <climits>
#include <cstdio>
#include <cstring>
#include <cwchar>

static constexpr wchar_t kWindowClassName[] = L"ComposeDcompHostWindowClass";

static uint32_t query_modifiers() {
    uint32_t mods = 0;
    const bool lctrl = (GetKeyState(VK_LCONTROL) & 0x8000) != 0;
    const bool rctrl = (GetKeyState(VK_RCONTROL) & 0x8000) != 0;
    const bool lalt  = (GetKeyState(VK_LMENU) & 0x8000) != 0;
    const bool ralt  = (GetKeyState(VK_RMENU) & 0x8000) != 0;
    const bool ctrl  = (GetKeyState(VK_CONTROL) & 0x8000) != 0;
    const bool alt   = (GetKeyState(VK_MENU) & 0x8000) != 0;

    if ((GetKeyState(VK_SHIFT) & 0x8000) != 0) mods |= DCOMP_MOD_SHIFT;
    if (ctrl) mods |= DCOMP_MOD_CTRL;
    if (alt)  mods |= DCOMP_MOD_ALT;
    if (((GetKeyState(VK_LWIN) & 0x8000) != 0) || ((GetKeyState(VK_RWIN) & 0x8000) != 0)) {
        mods |= DCOMP_MOD_META;
    }
    // Windows synthesizes LCTRL + RALT for AltGr on European keyboard layouts.
    // Mark MOD_ALT_GRAPH and strip the synthetic CTRL/ALT bits unless RCTRL/LALT is separately held.
    if (ralt && lctrl) {
        mods |= DCOMP_MOD_ALT_GRAPH;
        if (!rctrl) mods &= ~DCOMP_MOD_CTRL;
        if (!lalt)  mods &= ~DCOMP_MOD_ALT;
    }
    if ((GetKeyState(VK_CAPITAL) & 0x0001) != 0) mods |= DCOMP_MOD_CAPS_LOCK;
    if ((GetKeyState(VK_NUMLOCK) & 0x0001) != 0) mods |= DCOMP_MOD_NUM_LOCK;
    if ((GetKeyState(VK_SCROLL) & 0x0001) != 0)  mods |= DCOMP_MOD_SCROLL_LCK;
    return mods;
}

static uint32_t buttons_mask_from_wparam(WPARAM wParam) {
    uint32_t mask = 0;
    if ((wParam & MK_LBUTTON) != 0)  mask |= DCOMP_BTN_PRIMARY;
    if ((wParam & MK_RBUTTON) != 0)  mask |= DCOMP_BTN_SECONDARY;
    if ((wParam & MK_MBUTTON) != 0)  mask |= DCOMP_BTN_TERTIARY;
    if ((wParam & MK_XBUTTON1) != 0) mask |= DCOMP_BTN_BACK;
    if ((wParam & MK_XBUTTON2) != 0) mask |= DCOMP_BTN_FORWARD;
    return mask;
}

static HCURSOR load_system_cursor(int32_t cursor_id) {
    if (cursor_id == DCOMP_CURSOR_NONE) {
        return nullptr;
    }
    LPCWSTR idc = IDC_ARROW;
    switch (cursor_id) {
        case DCOMP_CURSOR_ARROW:     idc = IDC_ARROW; break;
        case DCOMP_CURSOR_IBEAM:     idc = IDC_IBEAM; break;
        case DCOMP_CURSOR_HAND:      idc = IDC_HAND; break;
        case DCOMP_CURSOR_CROSS:     idc = IDC_CROSS; break;
        case DCOMP_CURSOR_WAIT:      idc = IDC_WAIT; break;
        case DCOMP_CURSOR_SIZE_NS:   idc = IDC_SIZENS; break;
        case DCOMP_CURSOR_SIZE_WE:   idc = IDC_SIZEWE; break;
        case DCOMP_CURSOR_SIZE_NWSE: idc = IDC_SIZENWSE; break;
        case DCOMP_CURSOR_SIZE_NESW: idc = IDC_SIZENESW; break;
        case DCOMP_CURSOR_SIZE_ALL:  idc = IDC_SIZEALL; break;
        case DCOMP_CURSOR_NO:        idc = IDC_NO; break;
        default:                     idc = IDC_ARROW; break;
    }
    return LoadCursorW(nullptr, idc);
}

static uint32_t resolve_keydown_codepoint(WPARAM vk, UINT scancode, uint32_t modifiers) {
    // Allow AltGr combinations (e.g. AltGr+8 -> '[' on European layouts), while excluding Ctrl/Meta/plain-Alt shortcuts
    const bool alt_gr = (modifiers & DCOMP_MOD_ALT_GRAPH) != 0;
    const bool ctrl_or_meta = (modifiers & (DCOMP_MOD_CTRL | DCOMP_MOD_META)) != 0;
    const bool plain_alt = ((modifiers & DCOMP_MOD_ALT) != 0) && !alt_gr;
    if (ctrl_or_meta || plain_alt) {
        return 0;
    }
    BYTE kb_state[256]{};
    if (!GetKeyboardState(kb_state)) {
        return 0;
    }
    wchar_t buf[8]{};
    HKL hkl = GetKeyboardLayout(0);
    // Flag 0x4 (Win10 1607+): inspect translated character without mutating kernel dead-key state
    const int res = ToUnicodeEx(static_cast<UINT>(vk), scancode, kb_state, buf, 8, 0x4u, hkl);
    if (res <= 0) {
        return 0;
    }
    if (res >= 2 && buf[0] >= 0xD800 && buf[0] <= 0xDBFF && buf[1] >= 0xDC00 && buf[1] <= 0xDFFF) {
        return 0x10000u + (((static_cast<uint32_t>(buf[0]) - 0xD800u) << 10) | (static_cast<uint32_t>(buf[1]) - 0xDC00u));
    }
    const uint32_t cp = static_cast<uint32_t>(buf[0]);
    return (cp >= 0x20u && cp != 0x7Fu) ? cp : 0u;
}

static void emit_event(DcompWindow* win, DcompEvent& ev) {
    if (!win || !win->on_event) return;
    ev.timestamp_ms = GetTickCount64();
    win->on_event(win->user_data, &ev);
}

static int32_t resolve_key_location(WPARAM vk, UINT scancode, bool extended) {
    switch (vk) {
        case VK_SHIFT: {
            UINT mapped = MapVirtualKeyW(scancode, MAPVK_VSC_TO_VK_EX);
            return (mapped == VK_RSHIFT) ? DCOMP_KEY_LOC_RIGHT : DCOMP_KEY_LOC_LEFT;
        }
        case VK_LSHIFT:   return DCOMP_KEY_LOC_LEFT;
        case VK_RSHIFT:   return DCOMP_KEY_LOC_RIGHT;
        case VK_CONTROL:  return extended ? DCOMP_KEY_LOC_RIGHT : DCOMP_KEY_LOC_LEFT;
        case VK_LCONTROL: return DCOMP_KEY_LOC_LEFT;
        case VK_RCONTROL: return DCOMP_KEY_LOC_RIGHT;
        case VK_MENU:     return extended ? DCOMP_KEY_LOC_RIGHT : DCOMP_KEY_LOC_LEFT;
        case VK_LMENU:    return DCOMP_KEY_LOC_LEFT;
        case VK_RMENU:    return DCOMP_KEY_LOC_RIGHT;
        case VK_LWIN:     return DCOMP_KEY_LOC_LEFT;
        case VK_RWIN:     return DCOMP_KEY_LOC_RIGHT;
        case VK_NUMPAD0: case VK_NUMPAD1: case VK_NUMPAD2: case VK_NUMPAD3:
        case VK_NUMPAD4: case VK_NUMPAD5: case VK_NUMPAD6: case VK_NUMPAD7:
        case VK_NUMPAD8: case VK_NUMPAD9: case VK_MULTIPLY: case VK_ADD:
        case VK_SUBTRACT: case VK_DECIMAL: case VK_DIVIDE: case VK_SEPARATOR:
            return DCOMP_KEY_LOC_NUMPAD;
        case VK_INSERT: case VK_DELETE: case VK_HOME: case VK_END:
        case VK_PRIOR: case VK_NEXT: case VK_LEFT: case VK_RIGHT: case VK_UP: case VK_DOWN:
            return extended ? DCOMP_KEY_LOC_STANDARD : DCOMP_KEY_LOC_NUMPAD;
        case VK_RETURN:
            return extended ? DCOMP_KEY_LOC_NUMPAD : DCOMP_KEY_LOC_STANDARD;
        default:
            return DCOMP_KEY_LOC_STANDARD;
    }
}

static bool open_clipboard_with_retry(HWND owner) {
    for (int attempt = 0; attempt < 4; ++attempt) {
        if (OpenClipboard(owner)) {
            return true;
        }
        if (attempt < 3) {
            Sleep(5);
        }
    }
    return false;
}

static_assert(sizeof(DcompImeUpdate) == 64, "DcompImeUpdate ABI size mismatch");
static_assert(sizeof(DcompImeState) == 56, "DcompImeState ABI size mismatch");

static void emit_ime_update(DcompWindow* win, const DcompImeUpdate& update) {
    if (!win || win->closing || !win->on_ime || win->ime_suppress_callbacks ||
        !win->ime_enabled || win->ime_session_id == 0) {
        return;
    }
    win->on_ime(win->ime_user_data, &update);
}

static void cancel_win_ime_composition(DcompWindow* win) {
    if (!win || !win->hwnd) return;
    const bool prev_suppress = win->ime_suppress_callbacks;
    win->ime_suppress_callbacks = true;
    HIMC himc = ImmGetContext(win->hwnd);
    if (himc) {
        // Always cancel obsolete composition (never CPS_COMPLETE) so IMM32 never emits a duplicate
        // GCS_RESULTSTR when Compose already finalized or cleared the composition.
        ImmNotifyIME(himc, NI_COMPOSITIONSTR, CPS_CANCEL, 0);
        ImmReleaseContext(win->hwnd, himc);
    }
    win->ime_suppress_callbacks = prev_suppress;
    win->ime_composing = false;
    win->ime_char_echo.reset();
}

static void apply_ime_cursor_rect(DcompWindow* win) {
    if (!win || !win->hwnd || !win->ime_enabled || !win->has_ime_cursor_rect) return;
    HIMC himc = ImmGetContext(win->hwnd);
    if (!himc) return;

    COMPOSITIONFORM cf{};
    cf.dwStyle = CFS_POINT;
    cf.ptCurrentPos.x = win->ime_cursor_rect.left;
    cf.ptCurrentPos.y = win->ime_cursor_rect.top;
    ImmSetCompositionWindow(himc, &cf);

    CANDIDATEFORM cand{};
    cand.dwIndex = 0;
    cand.dwStyle = CFS_EXCLUDE;
    cand.ptCurrentPos.x = win->ime_cursor_rect.left;
    cand.ptCurrentPos.y = win->ime_cursor_rect.bottom;
    cand.rcArea = win->ime_cursor_rect;
    ImmSetCandidateWindow(himc, &cand);

    LOGFONTW lf{};
    lf.lfHeight = -std::max<LONG>(12, win->ime_cursor_rect.bottom - win->ime_cursor_rect.top);
    lf.lfCharSet = DEFAULT_CHARSET;
    ImmSetCompositionFontW(himc, &lf);

    ImmReleaseContext(win->hwnd, himc);
}

static LRESULT CALLBACK dcomp_wnd_proc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    DcompWindow* win = reinterpret_cast<DcompWindow*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    if (msg == WM_NCCREATE) {
        auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
        win = reinterpret_cast<DcompWindow*>(cs->lpCreateParams);
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(win));
        if (win) {
            win->hwnd = hwnd;
            win->wake_hwnd.store(hwnd, std::memory_order_release);
        }
        return DefWindowProcW(hwnd, msg, wParam, lParam);
    }
    if (!win) {
        return DefWindowProcW(hwnd, msg, wParam, lParam);
    }

    switch (msg) {
        case WM_NCDESTROY: {
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, 0);
            win->wake_hwnd.store(nullptr, std::memory_order_release);
            win->hwnd = nullptr;
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        case WM_ERASEBKGND:
            return 1;

        case WM_PAINT:
            ValidateRect(hwnd, nullptr);
            return 0;

        case kWmAppWake: {
            win->wake_pending.store(false, std::memory_order_release);
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_WAKE;
            emit_event(win, ev);
            return 0;
        }

        case WM_ENDSESSION: {
            // The session is ending (logoff, shutdown, restart): once this returns Windows may end the process, so
            // the host does its shutdown inside the callback (see DCOMP_EVENT_SESSION_ENDING).
            if (wParam) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_SESSION_ENDING;
                emit_event(win, ev);
            }
            return 0;
        }

        case WM_CLOSE: {
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_CLOSE_REQUESTED;
            emit_event(win, ev);
            return 0;
        }

        case WM_SETTINGCHANGE: {
            bool relevant = false;
            if (lParam != 0) {
                const auto* param = reinterpret_cast<const wchar_t*>(lParam);
                if (std::wcscmp(param, L"ImmersiveColorSet") == 0 ||
                    std::wcscmp(param, L"Mouse") == 0) {
                    relevant = true;
                }
            }
            if (wParam == SPI_SETDOUBLECLICKTIME ||
                wParam == SPI_SETDOUBLECLKWIDTH ||
                wParam == SPI_SETDOUBLECLKHEIGHT) {
                relevant = true;
            }
            if (relevant) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_THEME_CHANGED;
                ev.i0 = dcomp_get_system_theme();
                ev.i1 = dcomp_get_shell_theme();
                emit_event(win, ev);
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        case WM_SETFOCUS:
        case WM_KILLFOCUS: {
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_FOCUS_CHANGED;
            ev.i0 = (msg == WM_SETFOCUS) ? 1 : 0;
            ev.modifiers = query_modifiers();
            emit_event(win, ev);
            return 0;
        }

        case WM_ENTERSIZEMOVE: {
            win->in_size_move = true;
            SetTimer(hwnd, 0xDC01u, 16u, nullptr);
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_ENTER_SIZE_MOVE;
            emit_event(win, ev);
            return 0;
        }

        case WM_EXITSIZEMOVE: {
            KillTimer(hwnd, 0xDC01u);
            win->in_size_move = false;
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_EXIT_SIZE_MOVE;
            emit_event(win, ev);
            return 0;
        }

        case WM_TIMER: {
            if (wParam == 0xDC01u && win->in_size_move) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_WAKE;
                emit_event(win, ev);
                return 0;
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        case WM_SIZE: {
            const uint32_t w = LOWORD(lParam);
            const uint32_t h = HIWORD(lParam);
            if (wParam == SIZE_MINIMIZED) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_STATE_CHANGED;
                ev.i0 = DCOMP_PLACEMENT_MINIMIZED;
                emit_event(win, ev);
                return 0;
            }
            if (wParam == SIZE_MAXIMIZED || wParam == SIZE_RESTORED) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_STATE_CHANGED;
                ev.i0 = win->fullscreen
                    ? DCOMP_PLACEMENT_FULLSCREEN
                    : ((wParam == SIZE_MAXIMIZED) ? DCOMP_PLACEMENT_MAXIMIZED : DCOMP_PLACEMENT_NORMAL);
                emit_event(win, ev);
            }
            if (w > 0 && h > 0) {
                win->width_px = w;
                win->height_px = h;
                // Keep win->dpi_scale authoritative from CreateWindowExW and WM_DPICHANGED so
                // nested SetWindowPos() inside WM_DPICHANGED cannot clobber the new DPI scale.
                if (win->dpi_scale <= 0.0f) {
                    const UINT dpi = GetDpiForWindow(hwnd);
                    win->dpi_scale = (dpi > 0) ? (static_cast<float>(dpi) / 96.0f) : 1.0f;
                }
                if (win->on_sync_resize) {
                    win->on_sync_resize(win->user_data, w, h, win->dpi_scale);
                } else {
                    DcompEvent ev{};
                    ev.type = DCOMP_EVENT_RESIZED;
                    ev.i0 = static_cast<int32_t>(w);
                    ev.i1 = static_cast<int32_t>(h);
                    ev.f0 = win->dpi_scale;
                    emit_event(win, ev);
                }
            }
            return 0;
        }

        case WM_DPICHANGED: {
            const UINT dpi_x = LOWORD(wParam);
            const UINT dpi_y = HIWORD(wParam);
            if (dpi_x > 0) {
                win->dpi_scale = static_cast<float>(dpi_x) / 96.0f;
            }
            const auto* suggested = reinterpret_cast<const RECT*>(lParam);
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_DPI_CHANGED;
            ev.i2 = static_cast<int32_t>(dpi_x);
            ev.i3 = static_cast<int32_t>(dpi_y);
            ev.f0 = win->dpi_scale;
            if (suggested) {
                ev.i0 = suggested->right - suggested->left;
                ev.i1 = suggested->bottom - suggested->top;
            }
            emit_event(win, ev);
            // Do not override fullscreen monitor geometry with a suggested non-fullscreen rect
            if (suggested && !win->fullscreen) {
                SetWindowPos(
                    hwnd, nullptr,
                    suggested->left, suggested->top,
                    suggested->right - suggested->left,
                    suggested->bottom - suggested->top,
                    SWP_NOZORDER | SWP_NOACTIVATE
                );
            }
            return 0;
        }

        case WM_GETMINMAXINFO: {
            auto* mmi = reinterpret_cast<MINMAXINFO*>(lParam);
            if (win->fullscreen) {
                return 0;
            }
            const DWORD style = static_cast<DWORD>(GetWindowLongPtrW(hwnd, GWL_STYLE));
            const DWORD ex_style = static_cast<DWORD>(GetWindowLongPtrW(hwnd, GWL_EXSTYLE));
            const UINT dpi = GetDpiForWindow(hwnd);
            if (win->min_width_px > 0 || win->min_height_px > 0) {
                RECT rc{0, 0, static_cast<LONG>(win->min_width_px), static_cast<LONG>(win->min_height_px)};
                AdjustWindowRectExForDpi(&rc, style, FALSE, ex_style, dpi > 0 ? dpi : 96);
                if (win->min_width_px > 0)  mmi->ptMinTrackSize.x = rc.right - rc.left;
                if (win->min_height_px > 0) mmi->ptMinTrackSize.y = rc.bottom - rc.top;
            }
            if (win->max_width_px > 0 || win->max_height_px > 0) {
                RECT rc{0, 0, static_cast<LONG>(win->max_width_px), static_cast<LONG>(win->max_height_px)};
                AdjustWindowRectExForDpi(&rc, style, FALSE, ex_style, dpi > 0 ? dpi : 96);
                if (win->max_width_px > 0)  mmi->ptMaxTrackSize.x = rc.right - rc.left;
                if (win->max_height_px > 0) mmi->ptMaxTrackSize.y = rc.bottom - rc.top;
            }
            return 0;
        }

        case WM_SETCURSOR: {
            if (LOWORD(lParam) == HTCLIENT) {
                SetCursor(load_system_cursor(win->cursor_id));
                return TRUE;
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        case WM_MOUSEMOVE: {
            if (!win->mouse_inside) {
                win->mouse_inside = true;
                TRACKMOUSEEVENT tme{};
                tme.cbSize = sizeof(tme);
                tme.dwFlags = TME_LEAVE;
                tme.hwndTrack = hwnd;
                TrackMouseEvent(&tme);
            }
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_MOUSE_MOVE;
            ev.modifiers = query_modifiers();
            ev.buttons_mask = buttons_mask_from_wparam(wParam);
            ev.f0 = static_cast<float>(GET_X_LPARAM(lParam));
            ev.f1 = static_cast<float>(GET_Y_LPARAM(lParam));
            emit_event(win, ev);
            return 0;
        }

        case WM_MOUSELEAVE: {
            win->mouse_inside = false;
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_MOUSE_LEAVE;
            ev.modifiers = query_modifiers();
            emit_event(win, ev);
            return 0;
        }

        case WM_LBUTTONDOWN: case WM_LBUTTONUP:
        case WM_RBUTTONDOWN: case WM_RBUTTONUP:
        case WM_MBUTTONDOWN: case WM_MBUTTONUP:
        case WM_XBUTTONDOWN: case WM_XBUTTONUP: {
            int32_t btn = DCOMP_MOUSE_BUTTON_PRIMARY;
            bool down = false;
            switch (msg) {
                case WM_LBUTTONDOWN: btn = DCOMP_MOUSE_BUTTON_PRIMARY;   down = true;  break;
                case WM_LBUTTONUP:   btn = DCOMP_MOUSE_BUTTON_PRIMARY;   down = false; break;
                case WM_RBUTTONDOWN: btn = DCOMP_MOUSE_BUTTON_SECONDARY; down = true;  break;
                case WM_RBUTTONUP:   btn = DCOMP_MOUSE_BUTTON_SECONDARY; down = false; break;
                case WM_MBUTTONDOWN: btn = DCOMP_MOUSE_BUTTON_TERTIARY;  down = true;  break;
                case WM_MBUTTONUP:   btn = DCOMP_MOUSE_BUTTON_TERTIARY;  down = false; break;
                case WM_XBUTTONDOWN:
                    btn = (GET_XBUTTON_WPARAM(wParam) == XBUTTON1) ? DCOMP_MOUSE_BUTTON_BACK : DCOMP_MOUSE_BUTTON_FORWARD;
                    down = true;
                    break;
                case WM_XBUTTONUP:
                    btn = (GET_XBUTTON_WPARAM(wParam) == XBUTTON1) ? DCOMP_MOUSE_BUTTON_BACK : DCOMP_MOUSE_BUTTON_FORWARD;
                    down = false;
                    break;
                default: break;
            }
            const uint32_t mask = buttons_mask_from_wparam(wParam);
            if (down) {
                if (win->active_mouse_buttons == 0) {
                    SetCapture(hwnd);
                }
                win->active_mouse_buttons |= (1u << btn);
            } else {
                win->active_mouse_buttons &= ~(1u << btn);
                if (win->active_mouse_buttons == 0 && GetCapture() == hwnd) {
                    ReleaseCapture();
                }
            }
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_MOUSE_BUTTON;
            ev.modifiers = query_modifiers();
            ev.buttons_mask = mask;
            ev.i0 = btn;
            ev.i1 = down ? 1 : 0;
            ev.f0 = static_cast<float>(GET_X_LPARAM(lParam));
            ev.f1 = static_cast<float>(GET_Y_LPARAM(lParam));
            emit_event(win, ev);
            return (msg == WM_XBUTTONDOWN || msg == WM_XBUTTONUP) ? TRUE : 0;
        }

        case WM_CAPTURECHANGED: {
            if (win->active_mouse_buttons != 0) {
                win->active_mouse_buttons = 0;
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_POINTER_CANCEL;
                ev.flags = 0x2u; // mouse capture lost
                emit_event(win, ev);
            }
            return 0;
        }

        case WM_MOUSEWHEEL:
        case WM_MOUSEHWHEEL: {
            POINT pt{GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam)};
            ScreenToClient(hwnd, &pt);
            const float delta = static_cast<float>(GET_WHEEL_DELTA_WPARAM(wParam)) / static_cast<float>(WHEEL_DELTA);
            UINT scroll_lines = 3;
            SystemParametersInfoW(SPI_GETWHEELSCROLLLINES, 0, &scroll_lines, 0);

            DcompEvent ev{};
            ev.type = DCOMP_EVENT_MOUSE_WHEEL;
            ev.modifiers = query_modifiers();
            ev.buttons_mask = buttons_mask_from_wparam(wParam);
            // Preserve WHEEL_PAGESCROLL (0xFFFFFFFF -> -1) explicitly
            ev.i1 = (scroll_lines == WHEEL_PAGESCROLL) ? -1 : static_cast<int32_t>(scroll_lines);
            ev.f0 = static_cast<float>(pt.x);
            ev.f1 = static_cast<float>(pt.y);
            if (msg == WM_MOUSEWHEEL) {
                // Positive WM_MOUSEWHEEL is wheel-up; Compose scrollDelta.y negative scrolls up.
                ev.f2 = 0.0f;
                ev.f3 = -delta;
            } else {
                ev.f2 = delta;
                ev.f3 = 0.0f;
            }
            emit_event(win, ev);
            return 0;
        }

        case WM_KEYDOWN:
        case WM_SYSKEYDOWN:
        case WM_KEYUP:
        case WM_SYSKEYUP: {
            if (msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN) {
                win->ime_char_echo.reset();
            }
            if (wParam == VK_PROCESSKEY) {
                // Keystroke is being consumed by the active IMM32/TSF IME; do not forward as a normal Compose key.
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }
            const bool down = (msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN);
            const UINT scancode = (static_cast<UINT>(lParam) >> 16) & 0xFFu;
            const bool extended = ((lParam & (1LL << 24)) != 0);
            const bool repeat = down && ((lParam & (1LL << 30)) != 0);
            const int32_t loc = resolve_key_location(wParam, scancode, extended);
            const uint32_t mods = query_modifiers();
            uint32_t typed_cp = 0;
            if (down) {
                if (win->has_pre_translated_keydown && win->pre_translated_keydown_vk == wParam) {
                    typed_cp = win->pre_translated_keydown_cp;
                    win->has_pre_translated_keydown = false;
                } else {
                    typed_cp = resolve_keydown_codepoint(wParam, scancode, mods);
                }
            }

            DcompEvent ev{};
            ev.type = DCOMP_EVENT_KEY;
            ev.modifiers = mods;
            ev.i0 = static_cast<int32_t>(wParam);
            ev.i1 = static_cast<int32_t>(scancode);
            ev.i2 = loc;
            ev.i3 = down ? 1 : 0;
            ev.flags = (repeat ? 1u : 0u) | (extended ? 2u : 0u);
            ev.reserved = static_cast<uint64_t>(typed_cp);
            emit_event(win, ev);

            // Forward only true OS window-menu system combos (Alt+F4, Alt+Space); avoid DefWindowProc
            // entering the hidden menu-bar modal loop on bare Alt or F10.
            if (msg == WM_SYSKEYDOWN && (wParam == VK_F4 || wParam == VK_SPACE)) {
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }
            return 0;
        }

        case WM_SYSCHAR: {
            // Do NOT emit DCOMP_EVENT_CHAR for Alt+<key> shortcuts (prevents typing letters into TextFields).
            // Forward Alt+Space to DefWindowProc for the system window menu; suppress beep on other Alt combos.
            if (wParam == VK_SPACE) {
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }
            return 0;
        }

        case WM_IME_SETCONTEXT: {
            // Compose renders inline preedit text inside the focused TextField; hide the OS floating
            // composition box while preserving OS candidate windows.
            lParam &= ~ISC_SHOWUICOMPOSITIONWINDOW;
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        case WM_IME_STARTCOMPOSITION: {
            win->ime_char_echo.reset();
            apply_ime_cursor_rect(win);
            return 0;
        }

        case WM_IME_COMPOSITION: {
            if (win->ime_suppress_callbacks) {
                win->ime_composing = false;
                win->ime_char_echo.reset();
                return 0;
            }
            if (!win->ime_enabled || win->ime_session_id == 0) {
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }
            apply_ime_cursor_rect(win);
            if (lParam == 0) {
                const bool was_composing = win->ime_composing;
                win->ime_composing = false;
                win->ime_char_echo.reset();
                if (was_composing) {
                    DcompImeUpdate upd{};
                    upd.struct_size = sizeof(upd);
                    upd.flags = DCOMP_IME_FLAG_CLEAR_PREEDIT;
                    upd.session_id = win->ime_session_id;
                    upd.preedit_cursor_start = -1;
                    upd.preedit_cursor_end = -1;
                    emit_ime_update(win, upd);
                }
                return 0;
            }
            const bool has_result = (lParam & GCS_RESULTSTR) != 0;
            const bool has_comp = (lParam & GCS_COMPSTR) != 0;
            const bool has_cursor = (lParam & GCS_CURSORPOS) != 0;
            if (!has_result && !has_comp && !has_cursor) {
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }

            HIMC himc = ImmGetContext(hwnd);
            if (himc) {
                std::vector<uint16_t> result_buf;
                std::vector<uint16_t> comp_buf;
                DcompImeUpdate upd{};
                upd.struct_size = sizeof(upd);
                upd.session_id = win->ime_session_id;
                upd.preedit_cursor_start = -1;
                upd.preedit_cursor_end = -1;

                if (has_result) {
                    const LONG bytes = ImmGetCompositionStringW(himc, GCS_RESULTSTR, nullptr, 0);
                    if (bytes > 0) {
                        const size_t chars = static_cast<size_t>(bytes) / sizeof(uint16_t);
                        result_buf.resize(chars);
                        const LONG got = ImmGetCompositionStringW(himc, GCS_RESULTSTR, result_buf.data(), static_cast<DWORD>(bytes));
                        if (got > 0) {
                            const uint32_t actual_chars = static_cast<uint32_t>(static_cast<size_t>(got) / sizeof(uint16_t));
                            upd.flags |= DCOMP_IME_FLAG_COMMIT;
                            upd.commit_utf16 = result_buf.data();
                            upd.commit_len = actual_chars;
                            win->ime_char_echo.record_committed_result(result_buf.data(), actual_chars);
                            win->ime_composing = false;
                        }
                    }
                }
                if (has_comp) {
                    const LONG bytes = ImmGetCompositionStringW(himc, GCS_COMPSTR, nullptr, 0);
                    if (bytes >= 0) {
                        const size_t chars = static_cast<size_t>(bytes) / sizeof(uint16_t);
                        uint32_t actual_chars = 0;
                        if (bytes > 0) {
                            comp_buf.resize(chars);
                            const LONG got = ImmGetCompositionStringW(himc, GCS_COMPSTR, comp_buf.data(), static_cast<DWORD>(bytes));
                            if (got > 0) {
                                actual_chars = static_cast<uint32_t>(static_cast<size_t>(got) / sizeof(uint16_t));
                            }
                        }
                        if (actual_chars > 0) {
                            int32_t cpos = -1;
                            if (has_cursor) {
                                const LONG raw_pos = ImmGetCompositionStringW(himc, GCS_CURSORPOS, nullptr, 0);
                                if (raw_pos >= 0) {
                                    cpos = std::clamp<int32_t>(
                                        static_cast<int32_t>(raw_pos),
                                        0,
                                        static_cast<int32_t>(actual_chars)
                                    );
                                }
                            }
                            upd.flags |= DCOMP_IME_FLAG_PREEDIT;
                            upd.preedit_utf16 = comp_buf.data();
                            upd.preedit_len = actual_chars;
                            if (cpos >= 0) {
                                upd.flags |= DCOMP_IME_FLAG_PREEDIT_CURSOR;
                                upd.preedit_cursor_start = cpos;
                                upd.preedit_cursor_end = cpos;
                            }
                            if (!has_result) {
                                win->ime_char_echo.reset();
                            }
                            win->ime_composing = true;
                        } else {
                            // Ignore spurious empty preedit when no composition is active so normal selections are preserved.
                            if (win->ime_composing) {
                                upd.flags |= DCOMP_IME_FLAG_CLEAR_PREEDIT;
                            }
                            win->ime_composing = false;
                        }
                    }
                } else if (has_cursor && win->ime_composing) {
                    // Cursor-only GCS_CURSORPOS update: move inline caret inside existing composition without replacing text.
                    const LONG raw_pos = ImmGetCompositionStringW(himc, GCS_CURSORPOS, nullptr, 0);
                    if (raw_pos >= 0) {
                        upd.flags |= DCOMP_IME_FLAG_PREEDIT_CURSOR;
                        upd.preedit_cursor_start = static_cast<int32_t>(raw_pos);
                        upd.preedit_cursor_end = static_cast<int32_t>(raw_pos);
                    }
                }
                ImmReleaseContext(hwnd, himc);

                if (upd.flags != 0) {
                    emit_ime_update(win, upd);
                }
            }
            return 0;
        }

        case WM_IME_ENDCOMPOSITION: {
            const bool was_composing = win->ime_composing;
            win->ime_composing = false;
            win->ime_char_echo.reset();
            if (was_composing && !win->ime_suppress_callbacks && win->ime_enabled && win->ime_session_id != 0) {
                DcompImeUpdate upd{};
                upd.struct_size = sizeof(upd);
                upd.flags = DCOMP_IME_FLAG_CLEAR_PREEDIT;
                upd.session_id = win->ime_session_id;
                upd.preedit_cursor_start = -1;
                upd.preedit_cursor_end = -1;
                emit_ime_update(win, upd);
            }
            return 0;
        }

        case WM_IME_NOTIFY: {
            if (wParam == IMN_OPENCANDIDATE || wParam == IMN_CHANGECANDIDATE) {
                apply_ime_cursor_rect(win);
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        case WM_IME_CHAR: {
            if (win->ime_suppress_callbacks) {
                return 0;
            }
            if (!win->ime_enabled || win->ime_session_id == 0) {
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }
            // Suppress only code units that echo a recently committed GCS_RESULTSTR; forward
            // standalone WM_IME_CHAR characters (including UTF-16 surrogate pairs) via COMMIT.
            const uint16_t ch = static_cast<uint16_t>(wParam & 0xFFFFu);
            uint16_t commit_units[2]{};
            const uint32_t commit_len = win->ime_char_echo.consume_wm_ime_char(ch, commit_units);
            if (commit_len == 0) {
                return 0;
            }
            DcompImeUpdate upd{};
            upd.struct_size = sizeof(upd);
            upd.flags = DCOMP_IME_FLAG_COMMIT;
            upd.session_id = win->ime_session_id;
            upd.commit_utf16 = commit_units;
            upd.commit_len = commit_len;
            upd.preedit_cursor_start = -1;
            upd.preedit_cursor_end = -1;
            win->ime_composing = false;
            emit_ime_update(win, upd);
            return 0;
        }

        case WM_CHAR: {
            const wchar_t ch = static_cast<wchar_t>(wParam);
            uint32_t codepoint = 0;
            if (ch >= 0xD800 && ch <= 0xDBFF) {
                win->high_surrogate = ch;
                return 0;
            } else if (ch >= 0xDC00 && ch <= 0xDFFF) {
                if (win->high_surrogate != 0) {
                    codepoint = 0x10000u + (((static_cast<uint32_t>(win->high_surrogate) - 0xD800u) << 10) |
                                            (static_cast<uint32_t>(ch) - 0xDC00u));
                    win->high_surrogate = 0;
                } else {
                    return 0;
                }
            } else {
                win->high_surrogate = 0;
                codepoint = static_cast<uint32_t>(ch);
            }
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_CHAR;
            ev.modifiers = query_modifiers();
            ev.i2 = static_cast<int32_t>(codepoint);
            emit_event(win, ev);
            return 0;
        }

        case WM_POINTERDOWN:
        case WM_POINTERUPDATE:
        case WM_POINTERUP:
        case WM_POINTERCAPTURECHANGED: {
            const UINT32 pointer_id = GET_POINTERID_WPARAM(wParam);
            if (msg == WM_POINTERCAPTURECHANGED) {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_POINTER_CANCEL;
                ev.i0 = static_cast<int32_t>(pointer_id);
                ev.flags = 0x1u; // touch capture lost
                emit_event(win, ev);
                return 0;
            }
            POINTER_INPUT_TYPE ptype = PT_POINTER;
            if (GetPointerType(pointer_id, &ptype) && ptype == PT_TOUCH) {
                POINTER_TOUCH_INFO touch_info{};
                if (GetPointerTouchInfo(pointer_id, &touch_info)) {
                    if (msg == WM_POINTERDOWN && GetForegroundWindow() != hwnd) {
                        SetFocus(hwnd);
                    }
                    POINT pt = touch_info.pointerInfo.ptPixelLocation;
                    ScreenToClient(hwnd, &pt);
                    const bool canceled = (touch_info.pointerInfo.pointerFlags & POINTER_FLAG_CANCELED) != 0;
                    const float pressure = ((touch_info.touchMask & TOUCH_MASK_PRESSURE) != 0)
                        ? (static_cast<float>(touch_info.pressure) / 1024.0f)
                        : ((msg == WM_POINTERUP || canceled) ? 0.0f : 1.0f);

                    DcompEvent ev{};
                    ev.type = DCOMP_EVENT_POINTER_TOUCH;
                    ev.modifiers = query_modifiers();
                    ev.i0 = static_cast<int32_t>(pointer_id);
                    ev.i1 = canceled ? 4 : ((msg == WM_POINTERDOWN) ? 1 : ((msg == WM_POINTERUP) ? 3 : 2));
                    ev.f0 = static_cast<float>(pt.x);
                    ev.f1 = static_cast<float>(pt.y);
                    ev.f2 = pressure;
                    emit_event(win, ev);
                    return 0;
                }
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        default:
            return DefWindowProcW(hwnd, msg, wParam, lParam);
    }
}

static bool ensure_window_class_registered() {
    std::lock_guard<std::mutex> lock(g_state.mutex);
    if (g_state.window_class_atom != 0) {
        return true;
    }
    WNDCLASSEXW wc{};
    wc.cbSize = sizeof(wc);
    // Intentionally omit CS_DBLCLKS: Compose detects double/triple taps from normal Press/Release
    // sequences; enabling CS_DBLCLKS replaces the 2nd press with WM_*BUTTONDBLCLK.
    wc.style = 0;
    wc.lpfnWndProc = dcomp_wnd_proc;
    wc.hInstance = GetModuleHandleW(nullptr);
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    wc.hbrBackground = nullptr;
    wc.lpszClassName = kWindowClassName;
    ATOM atom = RegisterClassExW(&wc);
    if (atom == 0 && GetLastError() != ERROR_CLASS_ALREADY_EXISTS) {
        return false;
    }
    g_state.window_class_atom = atom != 0 ? atom : 1;
    return true;
}

static void apply_dark_titlebar(HWND hwnd, bool enabled) {
    BOOL val = enabled ? TRUE : FALSE;
    // DWMWA_USE_IMMERSIVE_DARK_MODE = 20 (Win10 2004+ / Win11), fallback 19
    if (FAILED(DwmSetWindowAttribute(hwnd, 20, &val, sizeof(val)))) {
        DwmSetWindowAttribute(hwnd, 19, &val, sizeof(val));
    }
}

static uint32_t clamp_dim(uint32_t val, uint32_t min_v, uint32_t max_v) {
    uint32_t out = std::max<uint32_t>(1u, val);
    if (min_v > 0 && out < min_v) out = min_v;
    if (max_v > 0 && out > max_v) out = max_v;
    return out;
}

// Restores a saved WINDOWPLACEMENT rcNormalPosition (workspace coordinates) matching Plezy's
// WindowPlacement.restored policy: convert saved workspace rect to screen coordinates once using
// the nearest monitor's offset, keep the saved rect unchanged if it intersects any live monitor at
// all, and otherwise place the saved width/height unchanged at the window's default origin (never
// shrinking it). Returns false if off-screen and the default origin could not be obtained (skip restore).
static bool resolve_restored_workspace_rect(const DcompWindow* win, RECT& ws_rc) {
    const LONG orig_w = std::max<LONG>(1, ws_rc.right - ws_rc.left);
    const LONG orig_h = std::max<LONG>(1, ws_rc.bottom - ws_rc.top);

    bool shown = false;
    HMONITOR nearest = MonitorFromRect(&ws_rc, MONITOR_DEFAULTTONEAREST);
    if (nearest) {
        MONITORINFO mi{};
        mi.cbSize = sizeof(mi);
        if (GetMonitorInfoW(nearest, &mi)) {
            const LONG off_x = mi.rcWork.left - mi.rcMonitor.left;
            const LONG off_y = mi.rcWork.top - mi.rcMonitor.top;
            RECT screen_rc{
                ws_rc.left + off_x,
                ws_rc.top + off_y,
                ws_rc.right + off_x,
                ws_rc.bottom + off_y,
            };
            shown = (MonitorFromRect(&screen_rc, MONITOR_DEFAULTTONULL) != nullptr);
        }
    }
    if (shown) {
        return true;
    }

    if (!win || !win->has_default_origin) {
        return false;
    }
    ws_rc.left = win->default_origin_x;
    ws_rc.top = win->default_origin_y;
    ws_rc.right = win->default_origin_x + orig_w;
    ws_rc.bottom = win->default_origin_y + orig_h;
    return true;
}

static bool compute_maximized_client_size(HWND hwnd, bool decorated, uint32_t& out_w, uint32_t& out_h) {
    if (!hwnd) return false;
    HMONITOR mon = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
    MONITORINFO mi{};
    mi.cbSize = sizeof(mi);
    if (!mon || !GetMonitorInfoW(mon, &mi)) return false;

    const RECT work = mi.rcWork;
    if (!decorated) {
        out_w = std::max<uint32_t>(1u, static_cast<uint32_t>(work.right - work.left));
        out_h = std::max<uint32_t>(1u, static_cast<uint32_t>(work.bottom - work.top));
        return true;
    }

    const DWORD style = static_cast<DWORD>(GetWindowLongPtrW(hwnd, GWL_STYLE));
    const DWORD ex_style = static_cast<DWORD>(GetWindowLongPtrW(hwnd, GWL_EXSTYLE));
    UINT dpi = GetDpiForWindow(hwnd);
    if (dpi == 0) dpi = 96;

    RECT border{0, 0, 0, 0};
    AdjustWindowRectExForDpi(&border, style, FALSE, ex_style, dpi);
    // A maximized overlapped window overhangs rcWork by its resize frame on left/right/bottom and
    // top resize border (border.bottom), keeping the caption inside rcWork. Ask WM_NCCALCSIZE for
    // the exact client area so Frame 0 matches ShowWindow(SW_SHOWMAXIMIZED) to the pixel.
    RECT max_client{
        work.left + border.left,
        work.top - border.bottom,
        work.right + border.right,
        work.bottom + border.bottom,
    };
    SendMessageW(hwnd, WM_NCCALCSIZE, FALSE, reinterpret_cast<LPARAM>(&max_client));
    out_w = std::max<uint32_t>(1u, static_cast<uint32_t>(max_client.right - max_client.left));
    out_h = std::max<uint32_t>(1u, static_cast<uint32_t>(max_client.bottom - max_client.top));
    return true;
}

static void prepare_hidden_maximized_geometry(DcompWindow* win, bool notify_resize) {
    if (!win || !win->hwnd) return;
    uint32_t max_w = win->width_px;
    uint32_t max_h = win->height_px;
    if (!compute_maximized_client_size(win->hwnd, win->decorated, max_w, max_h)) return;
    const UINT dpi = GetDpiForWindow(win->hwnd);
    if (dpi > 0) {
        win->dpi_scale = static_cast<float>(dpi) / 96.0f;
    }
    const bool changed = (max_w != win->width_px || max_h != win->height_px ||
                          (win->swap_chain && (max_w != win->swapchain_width_px || max_h != win->swapchain_height_px)));
    win->width_px = max_w;
    win->height_px = max_h;
    if (notify_resize && changed) {
        if (win->on_sync_resize) {
            win->on_sync_resize(win->user_data, win->width_px, win->height_px, win->dpi_scale);
        } else if (win->swap_chain) {
            dcomp_window_resize_swapchain(win, win->width_px, win->height_px);
        }
    }
}

static bool enter_fullscreen_internal(DcompWindow* win, bool keep_hidden) {
    if (!win || !win->hwnd) return false;
    if (win->fullscreen) return true;

    win->saved_style = static_cast<DWORD>(GetWindowLongPtrW(win->hwnd, GWL_STYLE));
    win->saved_ex_style = static_cast<DWORD>(GetWindowLongPtrW(win->hwnd, GWL_EXSTYLE));
    win->saved_placement = WINDOWPLACEMENT{};
    win->saved_placement.length = sizeof(WINDOWPLACEMENT);
    win->has_saved_placement = GetWindowPlacement(win->hwnd, &win->saved_placement) != FALSE;

    MONITORINFO mi{};
    mi.cbSize = sizeof(mi);
    HMONITOR mon = MonitorFromWindow(win->hwnd, MONITOR_DEFAULTTONEAREST);
    if (!GetMonitorInfoW(mon, &mi)) return false;

    win->fullscreen = true;
    const DWORD fs_style = (win->saved_style & ~(WS_OVERLAPPEDWINDOW | WS_MAXIMIZE | WS_MINIMIZE)) | WS_POPUP;
    SetWindowLongPtrW(win->hwnd, GWL_STYLE, fs_style);
    UINT swp_flags = SWP_NOOWNERZORDER | SWP_FRAMECHANGED;
    if (keep_hidden) {
        swp_flags |= SWP_NOACTIVATE | SWP_NOZORDER;
    }
    SetWindowPos(
        win->hwnd,
        keep_hidden ? nullptr : HWND_TOP,
        mi.rcMonitor.left, mi.rcMonitor.top,
        mi.rcMonitor.right - mi.rcMonitor.left,
        mi.rcMonitor.bottom - mi.rcMonitor.top,
        swp_flags
    );
    if (!keep_hidden) {
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_STATE_CHANGED;
        ev.i0 = DCOMP_PLACEMENT_FULLSCREEN;
        emit_event(win, ev);
    }
    return true;
}

extern "C" {

DCOMP_API DcompResult dcomp_window_create(const DcompWindowConfig* cfg, DcompWindow** out_win) {
    if (!cfg || !out_win || cfg->struct_size < sizeof(DcompWindowConfig)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (cfg->width_dp == 0 || cfg->height_dp == 0) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_win = nullptr;

    if (!g_state.initialized.load(std::memory_order_acquire)) {
        DcompResult init_res = dcomp_global_init(
            DCOMP_HOST_ABI_VERSION,
            (cfg->debug_layer ? DCOMP_INIT_FLAG_DEBUG_LAYER : 0u) |
            (cfg->prefer_warp ? DCOMP_INIT_FLAG_PREFER_WARP : 0u)
        );
        if (init_res != DCOMP_OK) {
            return init_res;
        }
    }

    if (!ensure_window_class_registered()) {
        return DCOMP_ERR_WIN32;
    }

    auto* win = new (std::nothrow) DcompWindow();
    if (!win) {
        return DCOMP_ERR_OUT_OF_MEMORY;
    }

    win->ui_thread_id = GetCurrentThreadId();
    win->resizable = (cfg->resizable != 0);
    win->decorated = (cfg->decorated != 0);
    win->debug_layer = (cfg->debug_layer != 0);
    win->prefer_warp = (cfg->prefer_warp != 0) || g_state.prefer_warp.load(std::memory_order_relaxed);

    DWORD style = 0;
    if (win->decorated) {
        style = WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX;
        if (win->resizable) {
            style |= WS_THICKFRAME | WS_MAXIMIZEBOX;
        }
    } else {
        style = WS_POPUP;
    }

    DWORD ex_style = WS_EX_NOREDIRECTIONBITMAP;
    if (cfg->always_on_top != 0) {
        ex_style |= WS_EX_TOPMOST;
    }

    UINT initial_dpi = GetDpiForSystem();
    if (initial_dpi == 0) initial_dpi = 96;
    const float initial_scale = static_cast<float>(initial_dpi) / 96.0f;

    const uint32_t req_w_px = std::max<uint32_t>(1u, static_cast<uint32_t>(cfg->width_dp * initial_scale + 0.5f));
    const uint32_t req_h_px = std::max<uint32_t>(1u, static_cast<uint32_t>(cfg->height_dp * initial_scale + 0.5f));

    RECT rc{0, 0, static_cast<LONG>(req_w_px), static_cast<LONG>(req_h_px)};
    AdjustWindowRectExForDpi(&rc, style, FALSE, ex_style, initial_dpi);

    const int win_x = (cfg->x == INT32_MIN) ? CW_USEDEFAULT : cfg->x;
    const int win_y = (cfg->y == INT32_MIN) ? CW_USEDEFAULT : cfg->y;
    const wchar_t* title = cfg->title_utf16 ? reinterpret_cast<const wchar_t*>(cfg->title_utf16) : L"Compose DirectComposition";

    // Enforce Per-Monitor DPI v2 on this window even if the host launcher manifest (e.g. java.exe / jpackage)
    // already locked process-level DPI awareness to System-Aware.
    const DPI_AWARENESS_CONTEXT prev_dpi_ctx =
        SetThreadDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);

    HWND hwnd = CreateWindowExW(
        ex_style,
        kWindowClassName,
        title,
        style,
        win_x,
        win_y,
        rc.right - rc.left,
        rc.bottom - rc.top,
        nullptr,
        nullptr,
        GetModuleHandleW(nullptr),
        win
    );
    if (prev_dpi_ctx) {
        SetThreadDpiAwarenessContext(prev_dpi_ctx);
    }
    if (!hwnd) {
        delete win;
        return DCOMP_ERR_WIN32;
    }
    win->hwnd = hwnd;
    win->wake_hwnd.store(hwnd, std::memory_order_release);
    // Start with IMM32 dissociated so CJK IMEs do not intercept keyboard shortcuts when no text field is focused.
    ImmAssociateContextEx(hwnd, nullptr, 0);

    // Record the window's default creation origin before applying any saved placement, so restoring
    // a placement from a disconnected monitor reuses this default origin with the saved size unchanged.
    WINDOWPLACEMENT init_wp{};
    init_wp.length = sizeof(init_wp);
    if (GetWindowPlacement(hwnd, &init_wp)) {
        win->default_origin_x = init_wp.rcNormalPosition.left;
        win->default_origin_y = init_wp.rcNormalPosition.top;
        win->has_default_origin = true;
    }

    // Apply initial placement BEFORE dcomp_graphics_init so first swapchain & Skia surface match
    // final restored monitor, DPI, and geometry (including fullscreen) with zero normal-window flash.
    if (cfg->initial_placement) {
        if (cfg->initial_placement->struct_size < sizeof(DcompWindowPlacement) ||
            cfg->initial_placement->width <= 0 ||
            cfg->initial_placement->height <= 0) {
            win->wake_hwnd.store(nullptr, std::memory_order_release);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, 0);
            DestroyWindow(hwnd);
            delete win;
            return DCOMP_ERR_INVALID_ARG;
        }
        RECT norm_rc{
            cfg->initial_placement->x,
            cfg->initial_placement->y,
            cfg->initial_placement->x + cfg->initial_placement->width,
            cfg->initial_placement->y + cfg->initial_placement->height,
        };
        if (resolve_restored_workspace_rect(win, norm_rc)) {
            WINDOWPLACEMENT wp{};
            wp.length = sizeof(wp);
            wp.rcNormalPosition = norm_rc;
            wp.showCmd = SW_HIDE;
            if (!SetWindowPlacement(hwnd, &wp)) {
                win->wake_hwnd.store(nullptr, std::memory_order_release);
                SetWindowLongPtrW(hwnd, GWLP_USERDATA, 0);
                DestroyWindow(hwnd);
                delete win;
                return DCOMP_ERR_WIN32;
            }
        }
        if (cfg->initial_placement->mode == DCOMP_PLACEMENT_FULLSCREEN) {
            enter_fullscreen_internal(win, /*keep_hidden=*/true);
        } else if (cfg->initial_placement->mode == DCOMP_PLACEMENT_MAXIMIZED) {
            win->pending_hidden_show_mode = DCOMP_PLACEMENT_MAXIMIZED;
        } else if (cfg->initial_placement->mode == DCOMP_PLACEMENT_MINIMIZED) {
            win->pending_hidden_show_mode = DCOMP_PLACEMENT_MINIMIZED;
        }
    } else {
        // If created on a secondary monitor with different DPI than system primary, adjust to target DPI cleanly
        const UINT actual_dpi_check = GetDpiForWindow(hwnd);
        if (actual_dpi_check > 0 && actual_dpi_check != initial_dpi) {
            const float actual_scale = static_cast<float>(actual_dpi_check) / 96.0f;
            const uint32_t adj_w = std::max<uint32_t>(1u, static_cast<uint32_t>(cfg->width_dp * actual_scale + 0.5f));
            const uint32_t adj_h = std::max<uint32_t>(1u, static_cast<uint32_t>(cfg->height_dp * actual_scale + 0.5f));
            RECT adj_rc{0, 0, static_cast<LONG>(adj_w), static_cast<LONG>(adj_h)};
            AdjustWindowRectExForDpi(&adj_rc, style, FALSE, ex_style, actual_dpi_check);
            SetWindowPos(
                hwnd, nullptr, 0, 0,
                adj_rc.right - adj_rc.left, adj_rc.bottom - adj_rc.top,
                SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE
            );
        }
    }

    const UINT actual_dpi = GetDpiForWindow(hwnd);
    win->dpi_scale = (actual_dpi > 0) ? (static_cast<float>(actual_dpi) / 96.0f) : initial_scale;

    RECT client_rc{};
    GetClientRect(hwnd, &client_rc);
    win->width_px = std::max<uint32_t>(1u, static_cast<uint32_t>(client_rc.right - client_rc.left));
    win->height_px = std::max<uint32_t>(1u, static_cast<uint32_t>(client_rc.bottom - client_rc.top));
    if (win->pending_hidden_show_mode == DCOMP_PLACEMENT_MAXIMIZED) {
        prepare_hidden_maximized_geometry(win, /*notify_resize=*/false);
    }

    if (cfg->dark_titlebar != 0) {
        apply_dark_titlebar(hwnd, true);
    }

    DcompResult gfx_res = dcomp_graphics_init(win);
    if (gfx_res != DCOMP_OK) {
        win->wake_hwnd.store(nullptr, std::memory_order_release);
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, 0);
        DestroyWindow(hwnd);
        delete win;
        return gfx_res;
    }

    if (cfg->visible != 0) {
        ShowWindow(hwnd, SW_SHOW);
    }

    *out_win = win;
    return DCOMP_OK;
}

DCOMP_API void dcomp_window_destroy(DcompWindow* win) {
    if (!win) return;
    win->closing = true;
    win->wake_hwnd.store(nullptr, std::memory_order_release);
    win->on_event = nullptr;
    win->on_sync_resize = nullptr;
    win->on_ime = nullptr;
    win->ime_user_data = nullptr;

    // Orphan any surviving caller-owned planes so they never hold dangling DcompWindow* pointers
    dcomp_planes_orphan_all(win);
    dcomp_graphics_destroy(win);

    // Clear icons from HWND and destroy window BEFORE freeing HICON handles
    if (win->hwnd) {
        if (win->icon_big) {
            SendMessageW(win->hwnd, WM_SETICON, ICON_BIG, 0);
        }
        if (win->icon_small) {
            SendMessageW(win->hwnd, WM_SETICON, ICON_SMALL, 0);
        }
        SetWindowLongPtrW(win->hwnd, GWLP_USERDATA, 0);
        DestroyWindow(win->hwnd);
        win->hwnd = nullptr;
    }
    if (win->icon_big) {
        DestroyIcon(win->icon_big);
        win->icon_big = nullptr;
    }
    if (win->icon_small) {
        DestroyIcon(win->icon_small);
        win->icon_small = nullptr;
    }
    delete win;
}

DCOMP_API void dcomp_window_show(DcompWindow* win, int32_t visible) {
    if (!win || !win->hwnd) return;
    if (!visible) {
        if (!win->fullscreen && IsZoomed(win->hwnd)) {
            win->pending_hidden_show_mode = DCOMP_PLACEMENT_MAXIMIZED;
        }
        ShowWindow(win->hwnd, SW_HIDE);
        return;
    }
    const int32_t show_mode = win->pending_hidden_show_mode;
    win->pending_hidden_show_mode = DCOMP_PLACEMENT_NORMAL;
    if (win->fullscreen) {
        ShowWindow(win->hwnd, SW_SHOW);
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_STATE_CHANGED;
        ev.i0 = DCOMP_PLACEMENT_FULLSCREEN;
        emit_event(win, ev);
    } else if (show_mode == DCOMP_PLACEMENT_MAXIMIZED) {
        ShowWindow(win->hwnd, SW_SHOWMAXIMIZED);
    } else if (show_mode == DCOMP_PLACEMENT_MINIMIZED) {
        ShowWindow(win->hwnd, SW_SHOWMINIMIZED);
    } else {
        ShowWindow(win->hwnd, SW_SHOW);
    }
}

DCOMP_API void dcomp_window_set_callbacks(
    DcompWindow* win,
    DcompEventCallback on_event,
    DcompSyncResizeCallback on_sync_resize,
    void* user_data
) {
    if (!win) return;
    win->on_event = on_event;
    win->on_sync_resize = on_sync_resize;
    win->user_data = user_data;
}

DCOMP_API DcompResult dcomp_window_poll_events(DcompWindow* win, int32_t* out_quit) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    if (out_quit) *out_quit = 0;

    MSG msg{};
    // Cap messages drained per tick to prevent render starvation under high-rate pointer floods
    for (int drained = 0; drained < 256 && PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE); ++drained) {
        if (msg.message == WM_QUIT) {
            if (out_quit) *out_quit = 1;
            break;
        }
        // Capture key-down character BEFORE TranslateMessage consumes any pending kernel dead-key state
        if ((msg.message == WM_KEYDOWN || msg.message == WM_SYSKEYDOWN) &&
            msg.hwnd == win->hwnd &&
            msg.wParam != VK_PROCESSKEY) {
            const UINT scancode = (static_cast<UINT>(msg.lParam) >> 16) & 0xFFu;
            win->pre_translated_keydown_vk = msg.wParam;
            win->pre_translated_keydown_cp = resolve_keydown_codepoint(msg.wParam, scancode, query_modifiers());
            win->has_pre_translated_keydown = true;
        }
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
        win->has_pre_translated_keydown = false;
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_wait_events(
    DcompWindow* win,
    uint32_t timeout_ms,
    int32_t wait_for_frame_latency,
    int32_t* out_frame_ready
) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    if (out_frame_ready) *out_frame_ready = 0;

    if (wait_for_frame_latency != 0 && win->frame_latency_waitable != nullptr) {
        HANDLE h = win->frame_latency_waitable;
        DWORD r = MsgWaitForMultipleObjectsEx(1, &h, timeout_ms, QS_ALLINPUT, MWMO_INPUTAVAILABLE);
        if (r == WAIT_FAILED) {
            return DCOMP_ERR_WIN32;
        }
        if (r == WAIT_OBJECT_0) {
            if (out_frame_ready) *out_frame_ready = 1;
        } else if (r == WAIT_OBJECT_0 + 1) {
            // MWMO_INPUTAVAILABLE returns WAIT_OBJECT_0 + 1 even when `h` is also signaled; poll non-blocking!
            if (WaitForSingleObject(h, 0) == WAIT_OBJECT_0) {
                if (out_frame_ready) *out_frame_ready = 1;
            }
        } else if (r == WAIT_TIMEOUT) {
            if (out_frame_ready) *out_frame_ready = -1; // Genuine DWM wait timeout (distinct from input wakeup 0)
        }
    } else {
        DWORD r = MsgWaitForMultipleObjectsEx(0, nullptr, timeout_ms, QS_ALLINPUT, MWMO_INPUTAVAILABLE);
        if (r == WAIT_FAILED) {
            return DCOMP_ERR_WIN32;
        }
    }
    return DCOMP_OK;
}

DCOMP_API void dcomp_window_wake(DcompWindow* win) {
    if (!win) return;
    HWND target = win->wake_hwnd.load(std::memory_order_acquire);
    if (!target) return;
    if (!win->wake_pending.exchange(true, std::memory_order_acq_rel)) {
        if (!PostMessageW(target, kWmAppWake, 0, 0)) {
            win->wake_pending.store(false, std::memory_order_release);
        }
    }
}

DCOMP_API void dcomp_window_set_title(DcompWindow* win, const uint16_t* utf16_title) {
    if (!win || !win->hwnd || !utf16_title) return;
    SetWindowTextW(win->hwnd, reinterpret_cast<const wchar_t*>(utf16_title));
}

DCOMP_API void dcomp_window_set_app_id(DcompWindow* win, const uint16_t* utf16_app_id) {
    // Wayland xdg_toplevel app_id hook; no-op on Win32.
    (void)win;
    (void)utf16_app_id;
}

DCOMP_API void dcomp_window_set_cursor(DcompWindow* win, int32_t cursor_id) {
    if (!win) return;
    win->cursor_id = cursor_id;
    if (win->mouse_inside && win->hwnd) {
        POINT pt{};
        if (GetCursorPos(&pt)) {
            LRESULT hit = SendMessageW(win->hwnd, WM_NCHITTEST, 0, MAKELPARAM(pt.x, pt.y));
            if (hit == HTCLIENT) {
                SetCursor(load_system_cursor(cursor_id));
            }
        }
    }
}

static void exit_fullscreen_internal(DcompWindow* win, bool restore_placement) {
    if (!win || !win->hwnd || !win->fullscreen) return;
    win->fullscreen = false;

    // Preserve live WS_EX_TOPMOST flag if toggled while fullscreen
    const DWORD current_ex = static_cast<DWORD>(GetWindowLongPtrW(win->hwnd, GWL_EXSTYLE));
    DWORD restored_ex = (win->saved_ex_style & ~WS_EX_TOPMOST) | (current_ex & WS_EX_TOPMOST);

    SetWindowLongPtrW(win->hwnd, GWL_STYLE, win->saved_style & ~(WS_MAXIMIZE | WS_MINIMIZE));
    SetWindowLongPtrW(win->hwnd, GWL_EXSTYLE, restored_ex);

    if (restore_placement && win->has_saved_placement) {
        WINDOWPLACEMENT wp = win->saved_placement;
        if (!IsWindowVisible(win->hwnd)) {
            wp.showCmd = SW_HIDE;
        } else if (wp.showCmd == SW_HIDE) {
            wp.showCmd = SW_SHOWNORMAL;
        }
        SetWindowPlacement(win->hwnd, &wp);
        SetWindowPos(win->hwnd, nullptr, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
    } else {
        SetWindowPos(win->hwnd, nullptr, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
    }
}

DCOMP_API void dcomp_window_set_placement_mode(DcompWindow* win, int32_t mode) {
    if (!win || !win->hwnd) return;
    const bool visible_now = IsWindowVisible(win->hwnd) != FALSE;

    if (mode == DCOMP_PLACEMENT_FULLSCREEN) {
        win->pending_hidden_show_mode = DCOMP_PLACEMENT_NORMAL;
        enter_fullscreen_internal(win, /*keep_hidden=*/!visible_now);
        return;
    }

    if (win->fullscreen) {
        exit_fullscreen_internal(win, /*restore_placement=*/(mode == DCOMP_PLACEMENT_NORMAL));
    }

    if (!visible_now) {
        // Defer ShowWindow until dcomp_window_show(win, 1) so Frame 0 renders at final geometry while hidden.
        win->pending_hidden_show_mode = mode;
        if (mode == DCOMP_PLACEMENT_MAXIMIZED) {
            prepare_hidden_maximized_geometry(win, /*notify_resize=*/true);
        }
        return;
    }

    win->pending_hidden_show_mode = DCOMP_PLACEMENT_NORMAL;
    switch (mode) {
        case DCOMP_PLACEMENT_MINIMIZED: ShowWindow(win->hwnd, SW_MINIMIZE); break;
        case DCOMP_PLACEMENT_MAXIMIZED: ShowWindow(win->hwnd, SW_MAXIMIZE); break;
        case DCOMP_PLACEMENT_NORMAL:
            ShowWindow(win->hwnd, SW_RESTORE);
            {
                DcompEvent ev{};
                ev.type = DCOMP_EVENT_STATE_CHANGED;
                ev.i0 = DCOMP_PLACEMENT_NORMAL;
                emit_event(win, ev);
            }
            break;
        default: break;
    }
}

DCOMP_API void dcomp_window_set_always_on_top(DcompWindow* win, int32_t enabled) {
    if (!win || !win->hwnd) return;
    SetWindowPos(
        win->hwnd,
        enabled ? HWND_TOPMOST : HWND_NOTOPMOST,
        0, 0, 0, 0,
        SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE
    );
}

DCOMP_API void dcomp_window_set_min_max_size(DcompWindow* win, uint32_t min_w, uint32_t min_h, uint32_t max_w, uint32_t max_h) {
    if (!win) return;
    win->min_width_px = min_w;
    win->min_height_px = min_h;
    win->max_width_px = max_w;
    win->max_height_px = max_h;

    if (win->hwnd && !win->fullscreen && !IsIconic(win->hwnd) && !IsZoomed(win->hwnd)) {
        const uint32_t clamped_w = clamp_dim(win->width_px, min_w, max_w);
        const uint32_t clamped_h = clamp_dim(win->height_px, min_h, max_h);
        if (clamped_w != win->width_px || clamped_h != win->height_px) {
            dcomp_window_set_bounds_px(win, INT32_MIN, INT32_MIN, clamped_w, clamped_h);
        }
    }
}

DCOMP_API void dcomp_window_set_dark_titlebar(DcompWindow* win, int32_t enabled) {
    if (!win || !win->hwnd) return;
    apply_dark_titlebar(win->hwnd, enabled != 0);
}

DCOMP_API DcompResult dcomp_window_set_icon_bgra(DcompWindow* win, const uint8_t* bgra_pixels, uint32_t width, uint32_t height) {
    return dcomp_window_set_icon_bgra_sized(win, DCOMP_ICON_SIZE_BOTH, bgra_pixels, width, height);
}

DCOMP_API DcompResult dcomp_window_set_icon_bgra_sized(DcompWindow* win, int32_t size, const uint8_t* bgra_pixels, uint32_t width, uint32_t height) {
    if (!win || !win->hwnd || !bgra_pixels ||
        width == 0 || height == 0 ||
        width > kMaxIconDimension || height > kMaxIconDimension ||
        size < DCOMP_ICON_SIZE_BOTH || size > DCOMP_ICON_SIZE_BIG) {
        return DCOMP_ERR_INVALID_ARG;
    }

    BITMAPV5HEADER bi{};
    bi.bV5Size = sizeof(BITMAPV5HEADER);
    bi.bV5Width = static_cast<LONG>(width);
    bi.bV5Height = -static_cast<LONG>(height); // top-down DIB
    bi.bV5Planes = 1;
    bi.bV5BitCount = 32;
    bi.bV5Compression = BI_BITFIELDS;
    bi.bV5RedMask   = 0x00FF0000;
    bi.bV5GreenMask = 0x0000FF00;
    bi.bV5BlueMask  = 0x000000FF;
    bi.bV5AlphaMask = 0xFF000000;

    HDC hdc = GetDC(nullptr);
    void* bits = nullptr;
    HBITMAP color_bmp = CreateDIBSection(hdc, reinterpret_cast<BITMAPINFO*>(&bi), DIB_RGB_COLORS, &bits, nullptr, 0);
    ReleaseDC(nullptr, hdc);
    if (!color_bmp || !bits) {
        if (color_bmp) DeleteObject(color_bmp);
        return DCOMP_ERR_WIN32;
    }

    std::memcpy(bits, bgra_pixels, static_cast<size_t>(width) * static_cast<size_t>(height) * 4u);

    // Zero-initialized 1bpp monochrome AND-mask (word-aligned scanlines) so alpha channel controls transparency cleanly
    const size_t mask_stride = ((static_cast<size_t>(width) + 15u) / 16u) * 2u;
    std::vector<uint8_t> mask_bits(mask_stride * static_cast<size_t>(height), 0);
    HBITMAP mask_bmp = CreateBitmap(static_cast<int>(width), static_cast<int>(height), 1, 1, mask_bits.data());

    ICONINFO ii{};
    ii.fIcon = TRUE;
    ii.hbmColor = color_bmp;
    ii.hbmMask = mask_bmp;
    HICON created = CreateIconIndirect(&ii);

    DeleteObject(color_bmp);
    if (mask_bmp) DeleteObject(mask_bmp);
    if (!created) {
        return DCOMP_ERR_WIN32;
    }
    const bool sets_big = size != DCOMP_ICON_SIZE_SMALL;
    const bool sets_small = size != DCOMP_ICON_SIZE_BIG;
    // BOTH: one image for both icons, each its own HICON (the window destroys each of its own).
    HICON new_big = sets_big ? created : nullptr;
    HICON new_small = sets_small ? (sets_big ? CopyIcon(created) : created) : nullptr;
    if (sets_small && !new_small) {
        DestroyIcon(created);
        return DCOMP_ERR_WIN32;
    }

    HICON old_big = sets_big ? win->icon_big : nullptr;
    HICON old_small = sets_small ? win->icon_small : nullptr;
    if (sets_big) win->icon_big = new_big;
    if (sets_small) win->icon_small = new_small;

    // Assign new icons to HWND BEFORE destroying the previous HICON handles
    if (sets_big) SendMessageW(win->hwnd, WM_SETICON, ICON_BIG, reinterpret_cast<LPARAM>(win->icon_big));
    if (sets_small) SendMessageW(win->hwnd, WM_SETICON, ICON_SMALL, reinterpret_cast<LPARAM>(win->icon_small));

    if (old_big) DestroyIcon(old_big);
    if (old_small) DestroyIcon(old_small);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_get_placement(DcompWindow* win, DcompWindowPlacement* out_placement) {
    if (!win || !win->hwnd || !out_placement || out_placement->struct_size < sizeof(DcompWindowPlacement)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (win->fullscreen && win->has_saved_placement) {
        out_placement->x = win->saved_placement.rcNormalPosition.left;
        out_placement->y = win->saved_placement.rcNormalPosition.top;
        out_placement->width = win->saved_placement.rcNormalPosition.right - win->saved_placement.rcNormalPosition.left;
        out_placement->height = win->saved_placement.rcNormalPosition.bottom - win->saved_placement.rcNormalPosition.top;
        out_placement->mode = DCOMP_PLACEMENT_FULLSCREEN;
        return DCOMP_OK;
    }
    WINDOWPLACEMENT wp{};
    wp.length = sizeof(wp);
    if (!GetWindowPlacement(win->hwnd, &wp)) {
        return DCOMP_ERR_WIN32;
    }
    out_placement->x = wp.rcNormalPosition.left;
    out_placement->y = wp.rcNormalPosition.top;
    out_placement->width = wp.rcNormalPosition.right - wp.rcNormalPosition.left;
    out_placement->height = wp.rcNormalPosition.bottom - wp.rcNormalPosition.top;
    if (win->fullscreen) {
        out_placement->mode = DCOMP_PLACEMENT_FULLSCREEN;
    } else if (!IsWindowVisible(win->hwnd) && win->pending_hidden_show_mode != DCOMP_PLACEMENT_NORMAL) {
        out_placement->mode = win->pending_hidden_show_mode;
    } else if (wp.showCmd == SW_SHOWMINIMIZED) {
        out_placement->mode = DCOMP_PLACEMENT_MINIMIZED;
    } else if (wp.showCmd == SW_SHOWMAXIMIZED) {
        out_placement->mode = DCOMP_PLACEMENT_MAXIMIZED;
    } else {
        out_placement->mode = DCOMP_PLACEMENT_NORMAL;
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_set_placement(DcompWindow* win, const DcompWindowPlacement* placement) {
    if (!win || !win->hwnd || !placement || placement->struct_size < sizeof(DcompWindowPlacement) ||
        placement->width <= 0 || placement->height <= 0) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (win->fullscreen && placement->mode != DCOMP_PLACEMENT_FULLSCREEN) {
        exit_fullscreen_internal(win, /*restore_placement=*/false);
    }
    const bool visible_now = IsWindowVisible(win->hwnd) != FALSE;
    RECT norm_rc{
        placement->x,
        placement->y,
        placement->x + placement->width,
        placement->y + placement->height,
    };
    if (resolve_restored_workspace_rect(win, norm_rc)) {
        WINDOWPLACEMENT wp{};
        wp.length = sizeof(wp);
        wp.rcNormalPosition = norm_rc;
        if (!visible_now) {
            // Keep hidden so placement before first show never flashes before Frame 0 renders
            wp.showCmd = SW_HIDE;
        } else if (placement->mode == DCOMP_PLACEMENT_MINIMIZED) {
            wp.showCmd = SW_SHOWMINIMIZED;
        } else if (placement->mode == DCOMP_PLACEMENT_MAXIMIZED) {
            wp.showCmd = SW_SHOWMAXIMIZED;
        } else {
            wp.showCmd = SW_SHOWNORMAL;
        }
        if (!SetWindowPlacement(win->hwnd, &wp)) {
            return DCOMP_ERR_WIN32;
        }
    }
    if (placement->mode == DCOMP_PLACEMENT_FULLSCREEN) {
        win->pending_hidden_show_mode = DCOMP_PLACEMENT_NORMAL;
        enter_fullscreen_internal(win, /*keep_hidden=*/!visible_now);
    } else if (!visible_now) {
        win->pending_hidden_show_mode = placement->mode;
        if (placement->mode == DCOMP_PLACEMENT_MAXIMIZED) {
            prepare_hidden_maximized_geometry(win, /*notify_resize=*/true);
            return DCOMP_OK;
        }
    } else {
        win->pending_hidden_show_mode = DCOMP_PLACEMENT_NORMAL;
    }

    const UINT actual_dpi = GetDpiForWindow(win->hwnd);
    if (actual_dpi > 0) {
        win->dpi_scale = static_cast<float>(actual_dpi) / 96.0f;
    }
    RECT client_rc{};
    if (GetClientRect(win->hwnd, &client_rc)) {
        const uint32_t cw = std::max<uint32_t>(1u, static_cast<uint32_t>(client_rc.right - client_rc.left));
        const uint32_t ch = std::max<uint32_t>(1u, static_cast<uint32_t>(client_rc.bottom - client_rc.top));
        win->width_px = cw;
        win->height_px = ch;
        // Compare against actual swapchain buffer dimensions (NOT win->width_px which WM_SIZE already updated!)
        if (!win->on_sync_resize && win->swap_chain &&
            (cw != win->swapchain_width_px || ch != win->swapchain_height_px)) {
            return dcomp_window_resize_swapchain(win, cw, ch);
        }
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_set_bounds_px(DcompWindow* win, int32_t x, int32_t y, uint32_t width_px, uint32_t height_px) {
    if (!win || !win->hwnd || width_px == 0 || height_px == 0) {
        return DCOMP_ERR_INVALID_ARG;
    }
    const uint32_t clamped_w = win->fullscreen ? width_px : clamp_dim(width_px, win->min_width_px, win->max_width_px);
    const uint32_t clamped_h = win->fullscreen ? height_px : clamp_dim(height_px, win->min_height_px, win->max_height_px);

    const DWORD style = static_cast<DWORD>(GetWindowLongPtrW(win->hwnd, GWL_STYLE));
    const DWORD ex_style = static_cast<DWORD>(GetWindowLongPtrW(win->hwnd, GWL_EXSTYLE));
    const UINT dpi = GetDpiForWindow(win->hwnd);
    RECT rc{0, 0, static_cast<LONG>(clamped_w), static_cast<LONG>(clamped_h)};
    AdjustWindowRectExForDpi(&rc, style, FALSE, ex_style, dpi > 0 ? dpi : 96);

    UINT flags = SWP_NOZORDER | SWP_NOACTIVATE;
    int target_x = x;
    int target_y = y;
    if (x == INT32_MIN && y == INT32_MIN) {
        flags |= SWP_NOMOVE;
    } else if (x == INT32_MIN || y == INT32_MIN) {
        RECT cur{};
        GetWindowRect(win->hwnd, &cur);
        if (x == INT32_MIN) target_x = cur.left;
        if (y == INT32_MIN) target_y = cur.top;
    }
    if (!SetWindowPos(win->hwnd, nullptr, target_x, target_y, rc.right - rc.left, rc.bottom - rc.top, flags)) {
        return DCOMP_ERR_WIN32;
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_get_client_rect_screen(
    DcompWindow* win,
    int32_t* out_left,
    int32_t* out_top,
    int32_t* out_right,
    int32_t* out_bottom
) {
    if (!win || !win->hwnd) return DCOMP_ERR_INVALID_ARG;
    RECT rc{};
    if (!GetClientRect(win->hwnd, &rc)) return DCOMP_ERR_WIN32;
    POINT tl{rc.left, rc.top};
    POINT br{rc.right, rc.bottom};
    ClientToScreen(win->hwnd, &tl);
    ClientToScreen(win->hwnd, &br);
    if (out_left)   *out_left = tl.x;
    if (out_top)    *out_top = tl.y;
    if (out_right)  *out_right = br.x;
    if (out_bottom) *out_bottom = br.y;
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_clipboard_get_text(DcompWindow* win, uint16_t* buf, uint32_t buf_chars, uint32_t* out_chars) {
    if (!out_chars) return DCOMP_ERR_INVALID_ARG;
    *out_chars = 0;

    if (!IsClipboardFormatAvailable(CF_UNICODETEXT)) {
        return DCOMP_ERR_NOT_FOUND;
    }

    HWND owner = win ? win->hwnd : nullptr;
    if (!open_clipboard_with_retry(owner)) {
        return DCOMP_ERR_WIN32;
    }
    HANDLE hdata = GetClipboardData(CF_UNICODETEXT);
    if (!hdata) {
        CloseClipboard();
        return DCOMP_ERR_NOT_FOUND;
    }
    const SIZE_T max_bytes = GlobalSize(hdata);
    const size_t max_wchars = max_bytes / sizeof(wchar_t);
    const auto* locked = static_cast<const wchar_t*>(GlobalLock(hdata));
    if (!locked) {
        CloseClipboard();
        return DCOMP_ERR_WIN32;
    }
    // Bounded length prevents over-read if an external process put non-NUL-terminated memory on clipboard
    const size_t len = wcsnlen(locked, max_wchars);
    *out_chars = static_cast<uint32_t>(len);
    DcompResult res = DCOMP_OK;
    if (buf && buf_chars > 0) {
        if (buf_chars < len + 1) {
            res = DCOMP_ERR_BUFFER_TOO_SMALL;
        } else {
            if (len > 0) {
                std::memcpy(buf, locked, len * sizeof(wchar_t));
            }
            buf[len] = 0;
        }
    }
    GlobalUnlock(hdata);
    CloseClipboard();
    return res;
}

DCOMP_API DcompResult dcomp_clipboard_set_text(DcompWindow* win, const uint16_t* utf16_text, uint32_t chars) {
    if (!win || !win->hwnd) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (!open_clipboard_with_retry(win->hwnd)) {
        return DCOMP_ERR_WIN32;
    }
    if (!EmptyClipboard()) {
        CloseClipboard();
        return DCOMP_ERR_WIN32;
    }
    if (!utf16_text || chars == 0) {
        // Put an explicit empty NUL-terminated CF_UNICODETEXT string so empty-text vs no-text stays distinct
        HGLOBAL hmem = GlobalAlloc(GMEM_MOVEABLE, sizeof(wchar_t));
        if (!hmem) {
            CloseClipboard();
            return DCOMP_ERR_OUT_OF_MEMORY;
        }
        auto* dst = static_cast<wchar_t*>(GlobalLock(hmem));
        if (dst) {
            dst[0] = L'\0';
            GlobalUnlock(hmem);
        }
        if (!SetClipboardData(CF_UNICODETEXT, hmem)) {
            GlobalFree(hmem);
            CloseClipboard();
            return DCOMP_ERR_WIN32;
        }
        CloseClipboard();
        return DCOMP_OK;
    }
    const size_t bytes = (static_cast<size_t>(chars) + 1u) * sizeof(wchar_t);
    HGLOBAL hmem = GlobalAlloc(GMEM_MOVEABLE, bytes);
    if (!hmem) {
        CloseClipboard();
        return DCOMP_ERR_OUT_OF_MEMORY;
    }
    auto* dst = static_cast<wchar_t*>(GlobalLock(hmem));
    if (!dst) {
        GlobalFree(hmem);
        CloseClipboard();
        return DCOMP_ERR_WIN32;
    }
    std::memcpy(dst, utf16_text, static_cast<size_t>(chars) * sizeof(wchar_t));
    dst[chars] = L'\0';
    GlobalUnlock(hmem);

    if (!SetClipboardData(CF_UNICODETEXT, hmem)) {
        GlobalFree(hmem);
        CloseClipboard();
        return DCOMP_ERR_WIN32;
    }
    CloseClipboard();
    return DCOMP_OK;
}

static bool is_allowed_uri_scheme_w(const wchar_t* uri) {
    if (!uri) return false;
    return (_wcsnicmp(uri, L"http://", 7) == 0) ||
           (_wcsnicmp(uri, L"https://", 8) == 0) ||
           (_wcsnicmp(uri, L"mailto:", 7) == 0);
}

DCOMP_API DcompResult dcomp_open_uri(const uint16_t* utf16_uri) {
    if (!utf16_uri) return DCOMP_ERR_INVALID_ARG;
    const auto* wuri = reinterpret_cast<const wchar_t*>(utf16_uri);
    if (!is_allowed_uri_scheme_w(wuri)) return DCOMP_ERR_INVALID_ARG;
    HINSTANCE res = ShellExecuteW(
        nullptr,
        L"open",
        wuri,
        nullptr,
        nullptr,
        SW_SHOWNORMAL
    );
    return (reinterpret_cast<intptr_t>(res) > 32) ? DCOMP_OK : DCOMP_ERR_WIN32;
}

DCOMP_API uint64_t dcomp_window_get_hwnd(DcompWindow* win) {
    if (!win || !win->hwnd) return 0;
    return ptr_to_u64(win->hwnd);
}

DCOMP_API uint32_t dcomp_get_wheel_scroll_lines(void) {
    UINT lines = 3;
    SystemParametersInfoW(SPI_GETWHEELSCROLLLINES, 0, &lines, 0);
    return static_cast<uint32_t>(lines);
}

DCOMP_API int32_t dcomp_window_bring_to_front(DcompWindow* win, const uint16_t* activation_token_utf16) {
    (void)activation_token_utf16;
    if (!win || !win->hwnd) return 0;
    if (!IsWindowVisible(win->hwnd)) {
        ShowWindow(win->hwnd, SW_SHOW);
    }
    if (IsIconic(win->hwnd)) {
        ShowWindow(win->hwnd, SW_RESTORE);
    }
    BringWindowToTop(win->hwnd);
    if (SetForegroundWindow(win->hwnd) && GetForegroundWindow() == win->hwnd) {
        return 1;
    }
    // Windows foreground lock prevented stealing focus from another process: request taskbar attention
    FLASHWINFO fi{};
    fi.cbSize = sizeof(fi);
    fi.hwnd = win->hwnd;
    fi.dwFlags = FLASHW_ALL | FLASHW_TIMERNOFG;
    fi.uCount = 3;
    fi.dwTimeout = 0;
    FlashWindowEx(&fi);
    return 0;
}

DCOMP_API int32_t dcomp_window_get_decoration_mode(DcompWindow* win) {
    if (!win) return DCOMP_DECORATION_NONE;
    return win->decorated ? DCOMP_DECORATION_SERVER_SIDE : DCOMP_DECORATION_NONE;
}

DCOMP_API int32_t dcomp_window_is_configured(DcompWindow* win) {
    return (win && win->hwnd) ? 1 : 0;
}

// Windows starts moves and resizes from the window (WM_NCLBUTTONDOWN), not from an input serial.
DCOMP_API void dcomp_window_set_active_gesture(DcompWindow*, int32_t, int32_t) {}

DCOMP_API void dcomp_window_begin_move(DcompWindow* win) {
    if (!win || !win->hwnd || win->fullscreen) return;
    win->active_mouse_buttons = 0;
    ReleaseCapture();
    SendMessageW(win->hwnd, WM_NCLBUTTONDOWN, HTCAPTION, 0);
}

DCOMP_API void dcomp_window_begin_resize(DcompWindow* win, int32_t edge) {
    if (!win || !win->hwnd || win->fullscreen || !win->resizable) return;
    WPARAM ht = 0;
    switch (edge) {
        case DCOMP_RESIZE_EDGE_TOP:          ht = HTTOP; break;
        case DCOMP_RESIZE_EDGE_BOTTOM:       ht = HTBOTTOM; break;
        case DCOMP_RESIZE_EDGE_LEFT:         ht = HTLEFT; break;
        case DCOMP_RESIZE_EDGE_RIGHT:        ht = HTRIGHT; break;
        case DCOMP_RESIZE_EDGE_TOP_LEFT:     ht = HTTOPLEFT; break;
        case DCOMP_RESIZE_EDGE_TOP_RIGHT:    ht = HTTOPRIGHT; break;
        case DCOMP_RESIZE_EDGE_BOTTOM_LEFT:  ht = HTBOTTOMLEFT; break;
        case DCOMP_RESIZE_EDGE_BOTTOM_RIGHT: ht = HTBOTTOMRIGHT; break;
        default: return;
    }
    win->active_mouse_buttons = 0;
    ReleaseCapture();
    SendMessageW(win->hwnd, WM_NCLBUTTONDOWN, ht, 0);
}

DCOMP_API void dcomp_window_show_window_menu(DcompWindow* win, int32_t x_px, int32_t y_px) {
    if (!win || !win->hwnd) return;
    HMENU sys_menu = GetSystemMenu(win->hwnd, FALSE);
    if (!sys_menu) return;
    const bool maximized = IsZoomed(win->hwnd) != FALSE;
    EnableMenuItem(sys_menu, SC_RESTORE, MF_BYCOMMAND | (maximized ? MF_ENABLED : MF_GRAYED));
    EnableMenuItem(sys_menu, SC_MAXIMIZE, MF_BYCOMMAND | ((win->resizable && !maximized) ? MF_ENABLED : MF_GRAYED));
    EnableMenuItem(sys_menu, SC_SIZE, MF_BYCOMMAND | ((win->resizable && !maximized) ? MF_ENABLED : MF_GRAYED));
    EnableMenuItem(sys_menu, SC_MOVE, MF_BYCOMMAND | (!maximized ? MF_ENABLED : MF_GRAYED));

    POINT pt{x_px, y_px};
    ClientToScreen(win->hwnd, &pt);
    win->active_mouse_buttons = 0;
    ReleaseCapture();
    const BOOL cmd = TrackPopupMenu(
        sys_menu,
        TPM_LEFTALIGN | TPM_TOPALIGN | TPM_RETURNCMD | TPM_RIGHTBUTTON,
        pt.x,
        pt.y,
        0,
        win->hwnd,
        nullptr
    );
    if (cmd > 0) {
        PostMessageW(win->hwnd, WM_SYSCOMMAND, static_cast<WPARAM>(cmd), 0);
    }
}

// Personalize's [value_name] (AppsUseLightTheme, SystemUsesLightTheme) as a DcompSystemTheme; UNKNOWN when unset.
static int32_t read_personalize_theme(const wchar_t* value_name) {
    DWORD value = 1;
    DWORD size = sizeof(value);
    const LSTATUS status = RegGetValueW(
        HKEY_CURRENT_USER,
        L"Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
        value_name,
        RRF_RT_REG_DWORD,
        nullptr,
        &value,
        &size
    );
    if (status == ERROR_SUCCESS) {
        return (value == 0) ? DCOMP_SYSTEM_THEME_DARK : DCOMP_SYSTEM_THEME_LIGHT;
    }
    return DCOMP_SYSTEM_THEME_UNKNOWN;
}

DCOMP_API int32_t dcomp_get_system_theme(void) {
    return read_personalize_theme(L"AppsUseLightTheme");
}

DCOMP_API int32_t dcomp_get_shell_theme(void) {
    return read_personalize_theme(L"SystemUsesLightTheme");
}

DCOMP_API uint32_t dcomp_get_double_click_time_ms(void) {
    const UINT ms = GetDoubleClickTime();
    if (ms < 100u || ms > 2000u) return 500u;
    return static_cast<uint32_t>(ms);
}

DCOMP_API void dcomp_window_get_double_click_size_px(DcompWindow* win, uint32_t* out_w_px, uint32_t* out_h_px) {
    UINT dpi = (win && win->hwnd) ? GetDpiForWindow(win->hwnd) : GetDpiForSystem();
    if (dpi == 0) dpi = 96;
    const int cx = GetSystemMetricsForDpi(SM_CXDOUBLECLK, dpi);
    const int cy = GetSystemMetricsForDpi(SM_CYDOUBLECLK, dpi);
    if (out_w_px) *out_w_px = static_cast<uint32_t>(std::max<int>(4, cx));
    if (out_h_px) *out_h_px = static_cast<uint32_t>(std::max<int>(4, cy));
}

DCOMP_API void dcomp_window_set_ime_callback(DcompWindow* win, DcompImeCallback on_ime, void* user_data) {
    if (!win) return;
    win->on_ime = on_ime;
    win->ime_user_data = user_data;
}

DCOMP_API void dcomp_window_set_ime_state(DcompWindow* win, const DcompImeState* state) {
    if (!win || !win->hwnd || !state || state->struct_size < sizeof(DcompImeState)) return;

    const bool want_enabled = ((state->flags & DCOMP_IME_STATE_ENABLED) != 0) && (state->session_id != 0);
    const bool want_active = want_enabled && (state->purpose != DCOMP_IME_PURPOSE_PASSWORD);
    const bool session_changed = (state->session_id != win->ime_session_id);

    if (!want_active) {
        if (win->ime_enabled || win->ime_composing) {
            cancel_win_ime_composition(win);
        }
        win->ime_enabled = false;
        win->ime_composing = false;
        win->ime_char_echo.reset();
        win->ime_session_id = want_enabled ? state->session_id : 0;
        win->ime_purpose = state->purpose;
        win->has_ime_cursor_rect = false;
        win->ime_cursor_rect = RECT{0, 0, 1, 20};
        ImmAssociateContextEx(win->hwnd, nullptr, 0);
        return;
    }

    if (!win->ime_enabled || session_changed) {
        if (win->ime_enabled || win->ime_composing) {
            cancel_win_ime_composition(win);
        }
        win->has_ime_cursor_rect = false;
        win->ime_cursor_rect = RECT{0, 0, 1, 20};
        win->ime_char_echo.reset();
        win->ime_composing = false;
        win->ime_session_id = state->session_id;
        win->ime_purpose = state->purpose;
        if (!win->ime_enabled) {
            win->ime_enabled = true;
            ImmAssociateContextEx(win->hwnd, nullptr, IACE_DEFAULT);
        }
    } else {
        win->ime_purpose = state->purpose;
    }

    if ((state->flags & DCOMP_IME_STATE_HAS_CURSOR_RECT) != 0) {
        const LONG w = std::max<LONG>(1, static_cast<LONG>(state->cursor_w_px));
        const LONG h = std::max<LONG>(1, static_cast<LONG>(state->cursor_h_px));
        win->ime_cursor_rect = RECT{state->cursor_x_px, state->cursor_y_px, state->cursor_x_px + w, state->cursor_y_px + h};
        win->has_ime_cursor_rect = true;
        apply_ime_cursor_rect(win);
    }
}

DCOMP_API void dcomp_window_reset_ime(DcompWindow* win, uint64_t session_id) {
    if (!win || !win->hwnd) return;
    if (session_id != 0 && session_id != win->ime_session_id) return;
    cancel_win_ime_composition(win);
}

} // extern "C"
