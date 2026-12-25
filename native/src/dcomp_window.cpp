#include "dcomp_host_internal.h"

#include <algorithm>
#include <cstdlib>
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

// Returns whether the application consumed the event (meaningful for keys only).
static bool emit_event(DcompWindow* win, DcompEvent& ev) {
    if (!win->on_event) return false;
    // Input that queued up behind a slow frame keeps the time it happened, widened to 64 bits.
    const uint64_t now = GetTickCount64();
    const uint32_t age = static_cast<uint32_t>(now) - static_cast<uint32_t>(GetMessageTime());
    ev.timestamp_ms = (age < 0x80000000u) ? now - std::min<uint64_t>(age, now) : now;
    return win->on_event(win->user_data, &ev) != 0;
}

static void emit_simple(DcompWindow* win, DcompEventType type) {
    DcompEvent ev{};
    ev.type = type;
    emit_event(win, ev);
}

// --- Placement -------------------------------------------------------------------------------------------------

// While the host moves the window to a rectangle whose size is already final, WM_DPICHANGED must not apply the
// suggested (rescaled) rectangle on top of it.
struct HostPlacingScope {
    DcompWindow* win;
    bool previous;
    explicit HostPlacingScope(DcompWindow* w) : win(w), previous(w->host_placing) { w->host_placing = true; }
    ~HostPlacingScope() { win->host_placing = previous; }
    HostPlacingScope(const HostPlacingScope&) = delete;
    HostPlacingScope& operator=(const HostPlacingScope&) = delete;
};

static int32_t window_mode(const DcompWindow* win) {
    if (!IsWindowVisible(win->hwnd)) return win->hidden_mode;
    if (IsIconic(win->hwnd)) return DCOMP_PLACEMENT_MINIMIZED;
    if (win->fullscreen) return DCOMP_PLACEMENT_FULLSCREEN;
    return IsZoomed(win->hwnd) ? DCOMP_PLACEMENT_MAXIMIZED : DCOMP_PLACEMENT_NORMAL;
}

static void emit_state(DcompWindow* win) {
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_STATE_CHANGED;
    ev.i0 = window_mode(win);
    emit_event(win, ev);
}

static void report_client_size(DcompWindow* win, uint32_t width, uint32_t height) {
    win->width_px = width;
    win->height_px = height;
    DcompEvent ev{};
    ev.type = DCOMP_EVENT_RESIZED;
    ev.i0 = static_cast<int32_t>(width);
    ev.i1 = static_cast<int32_t>(height);
    ev.f0 = win->dpi_scale;
    emit_event(win, ev);
}

static DWORD window_style(const DcompWindow* win) {
    return static_cast<DWORD>(GetWindowLongPtrW(win->hwnd, GWL_STYLE));
}

static RECT outer_rect_for_client(const DcompWindow* win, LONG width, LONG height, DWORD style, UINT dpi) {
    RECT rc{0, 0, width, height};
    AdjustWindowRectExForDpi(&rc, style, FALSE, static_cast<DWORD>(GetWindowLongPtrW(win->hwnd, GWL_EXSTYLE)), dpi);
    return rc;
}

static MONITORINFO monitor_info(HMONITOR monitor) {
    MONITORINFO mi{};
    mi.cbSize = sizeof(mi);
    GetMonitorInfoW(monitor, &mi);
    return mi;
}

// Windows keeps a maximized window inside the work area only with both WS_CAPTION and WS_MAXIMIZEBOX, and then lets
// the resize frame overhang it. Every other window would cover the taskbar; WM_WINDOWPOSCHANGING pins it to
// pinned_maximized_rect.
static bool maximizes_with_overhang(const DcompWindow* win) {
    return win->decorated && win->resizable;
}

// The work area, less 1 px on every edge with an auto-hide taskbar: a window covering that edge would keep the bar
// from sliding out.
static RECT pinned_maximized_rect(HMONITOR monitor) {
    const MONITORINFO mi = monitor_info(monitor);
    const auto has_auto_hide_bar = [&mi](UINT edge) {
        APPBARDATA bar{};
        bar.cbSize = sizeof(bar);
        bar.uEdge = edge;
        bar.rc = mi.rcMonitor;
        return SHAppBarMessage(ABM_GETAUTOHIDEBAREX, &bar) != 0;
    };
    RECT rc = mi.rcWork;
    if (has_auto_hide_bar(ABE_LEFT))   rc.left += 1;
    if (has_auto_hide_bar(ABE_TOP))    rc.top += 1;
    if (has_auto_hide_bar(ABE_RIGHT))  rc.right -= 1;
    if (has_auto_hide_bar(ABE_BOTTOM)) rc.bottom -= 1;
    return rc;
}

static bool get_windowed_rect(const DcompWindow* win, RECT& out) {
    if (win->fullscreen) {
        out = win->windowed_rect;
        return true;
    }
    WINDOWPLACEMENT wp{};
    wp.length = sizeof(wp);
    if (!GetWindowPlacement(win->hwnd, &wp)) return false;
    out = wp.rcNormalPosition;
    return true;
}

// Client size the hidden window will have once shown in hidden_mode, so Frame 0 already matches it.
static void sync_hidden_client_size(DcompWindow* win) {
    HWND hwnd = win->hwnd;
    if (IsIconic(hwnd)) return; // no meaningful client area; WM_SIZE follows when it is restored

    RECT rc{};
    if (win->hidden_mode == DCOMP_PLACEMENT_MAXIMIZED) {
        const HMONITOR monitor = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
        if (!maximizes_with_overhang(win)) {
            rc = pinned_maximized_rect(monitor);
        } else {
            rc = monitor_info(monitor).rcWork;
            const RECT frame = outer_rect_for_client(win, 0, 0, window_style(win), GetDpiForWindow(hwnd));
            rc.left += frame.left;
            rc.top -= frame.bottom; // the caption stays inside the work area
            rc.right += frame.right;
            rc.bottom += frame.bottom;
        }
        SendMessageW(hwnd, WM_NCCALCSIZE, FALSE, reinterpret_cast<LPARAM>(&rc));
    } else if (win->hidden_mode == DCOMP_PLACEMENT_NORMAL && IsZoomed(hwnd) && get_windowed_rect(win, rc)) {
        SendMessageW(hwnd, WM_NCCALCSIZE, FALSE, reinterpret_cast<LPARAM>(&rc));
    } else {
        GetClientRect(hwnd, &rc);
    }
    const uint32_t width = static_cast<uint32_t>(std::max<LONG>(1, rc.right - rc.left));
    const uint32_t height = static_cast<uint32_t>(std::max<LONG>(1, rc.bottom - rc.top));
    if (width != win->width_px || height != win->height_px) {
        report_client_size(win, width, height);
    }
}

// Takes the rectangle a fullscreen window returns to along to another monitor: the same place in its work area, at that
// monitor's scale and no larger than the work area.
static void move_windowed_rect(DcompWindow* win, HMONITOR from, HMONITOR to) {
    UINT from_dpi = 0;
    UINT to_dpi = 0;
    UINT dpi_y = 0;
    if (FAILED(GetDpiForMonitor(from, MDT_EFFECTIVE_DPI, &from_dpi, &dpi_y)) ||
        FAILED(GetDpiForMonitor(to, MDT_EFFECTIVE_DPI, &to_dpi, &dpi_y))) {
        return;
    }
    const auto scaled = [&](LONG px) -> LONG { return MulDiv(px, static_cast<int>(to_dpi), static_cast<int>(from_dpi)); };
    const RECT source = monitor_info(from).rcMonitor;
    const MONITORINFO target = monitor_info(to);
    const LONG work_width = target.rcWork.right - target.rcWork.left;
    const LONG work_height = target.rcWork.bottom - target.rcWork.top;

    RECT& rect = win->windowed_rect;
    const LONG width = std::min(scaled(rect.right - rect.left), work_width);
    const LONG height = std::min(scaled(rect.bottom - rect.top), work_height);
    // In workspace coordinates the work area starts at the monitor's corner.
    rect.left = target.rcMonitor.left + std::clamp<LONG>(scaled(rect.left - source.left), 0, work_width - width);
    rect.top = target.rcMonitor.top + std::clamp<LONG>(scaled(rect.top - source.top), 0, work_height - height);
    rect.right = rect.left + width;
    rect.bottom = rect.top + height;
}

// The monitor a moved window belongs on. A window from a larger monitor can still overlap that one the most, so the
// monitor its corner is on wins when the corner is nearer to that monitor's own corner.
static HMONITOR destination_monitor(const RECT& target) {
    const HMONITOR overlapped = MonitorFromRect(&target, MONITOR_DEFAULTTONULL);
    const HMONITOR entered = MonitorFromPoint(POINT{target.left, target.top}, MONITOR_DEFAULTTONULL);
    if (!entered || entered == overlapped) return overlapped;
    const auto corner_distance = [&](HMONITOR monitor) -> LONG {
        const RECT rc = monitor_info(monitor).rcMonitor;
        return std::abs(target.left - rc.left) + std::abs(target.top - rc.top);
    };
    return corner_distance(entered) < corner_distance(overlapped) ? entered : overlapped;
}

// Windows moves a fullscreen window to another monitor (Win+Shift+Arrow) at its old size. Make every move and resize
// cover the monitor it lands on.
static void fit_fullscreen(DcompWindow* win, WINDOWPOS* pos) {
    constexpr UINT kKeepRect = SWP_NOMOVE | SWP_NOSIZE;
    if ((pos->flags & kKeepRect) == kKeepRect) return;
    RECT target{};
    GetWindowRect(win->hwnd, &target);
    if ((pos->flags & SWP_NOMOVE) == 0) OffsetRect(&target, pos->x - target.left, pos->y - target.top);
    if ((pos->flags & SWP_NOSIZE) == 0) {
        target.right = target.left + pos->cx;
        target.bottom = target.top + pos->cy;
    }
    // No previous monitor: the window is being restored from where it was parked, or its monitor was removed.
    const HMONITOR previous = MonitorFromWindow(win->hwnd, MONITOR_DEFAULTTONULL);
    const bool shell_move = previous && !win->host_placing;
    const HMONITOR monitor = shell_move ? destination_monitor(target) : MonitorFromRect(&target, MONITOR_DEFAULTTONULL);
    if (!monitor) return; // a window being minimized is parked outside every monitor
    const HMONITOR from = MonitorFromRect(&win->windowed_rect, MONITOR_DEFAULTTONEAREST);
    if (shell_move && previous != monitor && from != monitor) move_windowed_rect(win, from, monitor);

    const RECT rc = monitor_info(monitor).rcMonitor;
    pos->x = rc.left;
    pos->y = rc.top;
    pos->cx = rc.right - rc.left;
    pos->cy = rc.bottom - rc.top;
    pos->flags &= ~kKeepRect;
}

static void cover_monitor(DcompWindow* win, UINT extra_flags) {
    HostPlacingScope placing(win);
    const RECT rc = monitor_info(MonitorFromWindow(win->hwnd, MONITOR_DEFAULTTONEAREST)).rcMonitor;
    UINT flags = SWP_NOOWNERZORDER | extra_flags;
    if (!IsWindowVisible(win->hwnd)) flags |= SWP_NOACTIVATE | SWP_NOZORDER;
    SetWindowPos(win->hwnd, HWND_TOP, rc.left, rc.top, rc.right - rc.left, rc.bottom - rc.top, flags);
}

static int show_command(int32_t mode) {
    switch (mode) {
        case DCOMP_PLACEMENT_MINIMIZED: return SW_MINIMIZE;
        case DCOMP_PLACEMENT_MAXIMIZED: return SW_SHOWMAXIMIZED;
        default:                        return SW_SHOWNORMAL;
    }
}

static void show_in_mode(DcompWindow* win, int32_t mode) {
    HWND hwnd = win->hwnd;
    if (mode == DCOMP_PLACEMENT_FULLSCREEN) {
        ShowWindow(hwnd, IsIconic(hwnd) ? SW_RESTORE : SW_SHOW);
        cover_monitor(win, 0);
    } else if (mode == DCOMP_PLACEMENT_NORMAL && !IsIconic(hwnd) && !IsZoomed(hwnd)) {
        ShowWindow(hwnd, SW_SHOW); // SW_SHOWNORMAL would move a snapped window back to its unsnapped rectangle
    } else {
        ShowWindow(hwnd, show_command(mode));
        if (mode == DCOMP_PLACEMENT_NORMAL && IsZoomed(hwnd)) {
            ShowWindow(hwnd, SW_RESTORE); // it was minimized from maximized and came back maximized
        }
    }
    emit_state(win);
}

// The one path that changes placement: windowed rectangle (workspace coordinates, null = keep) plus target mode.
// A hidden window stays hidden and takes the mode on the next show. Minimizing keeps fullscreen underneath.
static DcompResult apply_placement(DcompWindow* win, const RECT* requested, int32_t mode) {
    HWND hwnd = win->hwnd;
    const bool visible = IsWindowVisible(hwnd) != FALSE;
    RECT rect{};
    if (requested) {
        rect = *requested;
    } else if (!get_windowed_rect(win, rect)) {
        return DCOMP_ERR_WIN32;
    }
    if (!visible) win->hidden_mode = mode;

    if (win->fullscreen && (mode == DCOMP_PLACEMENT_FULLSCREEN || mode == DCOMP_PLACEMENT_MINIMIZED)) {
        win->windowed_rect = rect;
    } else {
        const bool leaving_fullscreen = win->fullscreen;
        if (leaving_fullscreen) {
            // Visibility and min/max bits belong to the window manager and may have changed since entering.
            constexpr DWORD kLiveBits = WS_VISIBLE | WS_MINIMIZE | WS_MAXIMIZE;
            win->fullscreen = false;
            SetWindowLongPtrW(hwnd, GWL_STYLE, (win->windowed_style & ~kLiveBits) | (window_style(win) & kLiveBits));
        }
        if (requested || leaving_fullscreen || (mode == DCOMP_PLACEMENT_FULLSCREEN && IsIconic(hwnd))) {
            WINDOWPLACEMENT wp{};
            wp.length = sizeof(wp);
            wp.rcNormalPosition = rect;
            wp.showCmd = static_cast<UINT>(visible ? show_command(mode) : SW_HIDE);
            HostPlacingScope placing(win);
            const BOOL placed = SetWindowPlacement(hwnd, &wp);
            if (leaving_fullscreen) {
                SetWindowPos(hwnd, nullptr, 0, 0, 0, 0,
                             SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED);
            }
            if (!placed) return DCOMP_ERR_WIN32;
        }
        if (mode == DCOMP_PLACEMENT_FULLSCREEN) {
            win->windowed_style = window_style(win);
            win->windowed_rect = rect;
            win->fullscreen = true;
            constexpr DWORD kFrameBits = WS_CAPTION | WS_THICKFRAME | WS_MAXIMIZEBOX | WS_MAXIMIZE;
            SetWindowLongPtrW(hwnd, GWL_STYLE, (win->windowed_style & ~kFrameBits) | WS_POPUP);
            cover_monitor(win, SWP_FRAMECHANGED);
        }
    }

    if (visible) {
        show_in_mode(win, mode);
    } else {
        sync_hidden_client_size(win);
    }
    return DCOMP_OK;
}

// Screen minus workspace coordinates on that monitor.
static POINT workspace_offset(HMONITOR monitor) {
    const MONITORINFO mi = monitor_info(monitor);
    return POINT{mi.rcWork.left - mi.rcMonitor.left, mi.rcWork.top - mi.rcMonitor.top};
}

// Applies a saved placement. A rectangle that no longer touches any monitor keeps its size and moves to the origin
// the window was created at.
static DcompResult restore_placement(DcompWindow* win, const DcompWindowPlacement& placement) {
    RECT rect{placement.x, placement.y, placement.x + placement.width, placement.y + placement.height};
    const POINT offset = workspace_offset(MonitorFromRect(&rect, MONITOR_DEFAULTTONEAREST));
    RECT screen = rect;
    OffsetRect(&screen, offset.x, offset.y);
    if (!MonitorFromRect(&screen, MONITOR_DEFAULTTONULL)) {
        OffsetRect(&rect, win->default_origin.x - rect.left, win->default_origin.y - rect.top);
    }
    return apply_placement(win, &rect, placement.mode);
}

static bool is_valid_placement(const DcompWindowPlacement* p) {
    return p && p->struct_size >= sizeof(DcompWindowPlacement) && p->width > 0 && p->height > 0;
}

static void run_window_menu(DcompWindow* win, POINT pt) {
    HMENU menu = GetSystemMenu(win->hwnd, FALSE);
    if (!menu) return;
    const bool maximized = IsZoomed(win->hwnd) != FALSE;
    const auto enable = [menu](UINT item, bool enabled) {
        EnableMenuItem(menu, item, MF_BYCOMMAND | (enabled ? MF_ENABLED : MF_GRAYED));
    };
    enable(SC_RESTORE, maximized);
    enable(SC_MAXIMIZE, win->resizable && !maximized);
    enable(SC_SIZE, win->resizable && !maximized);
    enable(SC_MOVE, !maximized);

    ClientToScreen(win->hwnd, &pt);
    const BOOL cmd = TrackPopupMenu(
        menu, TPM_LEFTALIGN | TPM_TOPALIGN | TPM_RETURNCMD | TPM_RIGHTBUTTON, pt.x, pt.y, 0, win->hwnd, nullptr);
    if (cmd > 0) {
        PostMessageW(win->hwnd, WM_SYSCOMMAND, static_cast<WPARAM>(cmd), 0);
    }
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
    if (!win->on_ime || win->ime_suppress_callbacks || !win->ime_enabled || win->ime_session_id == 0) {
        return;
    }
    win->on_ime(win->ime_user_data, &update);
}

static void cancel_win_ime_composition(DcompWindow* win) {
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
}

static void apply_ime_cursor_rect(DcompWindow* win) {
    if (!win->ime_enabled || !win->has_ime_cursor_rect) return;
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

constexpr UINT_PTR kModalLoopTimerId = 0xDC01u;

static LRESULT CALLBACK dcomp_wnd_proc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    DcompWindow* win = reinterpret_cast<DcompWindow*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    if (msg == WM_NCCREATE) {
        auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
        win = reinterpret_cast<DcompWindow*>(cs->lpCreateParams);
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(win));
        win->hwnd = hwnd;
        return DefWindowProcW(hwnd, msg, wParam, lParam);
    }
    if (!win) {
        return DefWindowProcW(hwnd, msg, wParam, lParam);
    }

    switch (msg) {
        case WM_ERASEBKGND:
            return 1;

        case WM_PAINT:
            ValidateRect(hwnd, nullptr);
            return 0;

        case kWmAppWake: {
            // Only unblocks wait_events. Inside a modal loop the timer paces frames; answering every wake there
            // would let an animation re-post itself without limit and starve the drag.
            win->wake_pending.store(false, std::memory_order_release);
            return 0;
        }

        case kWmAppShowWindowMenu:
            run_window_menu(win, POINT{GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam)});
            return 0;

        case WM_CLOSE:
            emit_simple(win, DCOMP_EVENT_CLOSE_REQUESTED);
            return 0;

        case WM_ENDSESSION:
            // Logoff, shutdown or restart: Windows may end the process once this returns, so the host shuts down
            // inside the callback.
            if (wParam) {
                emit_simple(win, DCOMP_EVENT_SESSION_ENDING);
            }
            return 0;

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

        case WM_NCLBUTTONDOWN:
            // DefWindowProc waits for the mouse to move, or for half a second, before it enters the move loop, whose
            // timer keeps frames and tasks going. A move to where the cursor already is ends that wait at once.
            if (wParam == HTCAPTION) {
                POINT pt{};
                GetCursorPos(&pt);
                ScreenToClient(hwnd, &pt);
                PostMessageW(hwnd, WM_MOUSEMOVE, 0, MAKELPARAM(pt.x, pt.y));
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);

        case WM_ENTERSIZEMOVE:
        case WM_ENTERMENULOOP:
            SetTimer(hwnd, kModalLoopTimerId, 16u, nullptr);
            return 0;

        case WM_EXITSIZEMOVE:
        case WM_EXITMENULOOP:
            KillTimer(hwnd, kModalLoopTimerId);
            return 0;

        case WM_TIMER:
            if (wParam == kModalLoopTimerId) {
                emit_simple(win, DCOMP_EVENT_WAKE);
                return 0;
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);

        case WM_WINDOWPOSCHANGING: {
            auto* pos = reinterpret_cast<WINDOWPOS*>(lParam);
            if (win->fullscreen) {
                fit_fullscreen(win, pos);
            } else if (!maximizes_with_overhang(win) && IsZoomed(hwnd) && (pos->flags & SWP_NOSIZE) == 0) {
                const RECT target{pos->x, pos->y, pos->x + pos->cx, pos->y + pos->cy};
                const RECT rc = pinned_maximized_rect(MonitorFromRect(&target, MONITOR_DEFAULTTONEAREST));
                pos->x = rc.left;
                pos->y = rc.top;
                pos->cx = rc.right - rc.left;
                pos->cy = rc.bottom - rc.top;
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        case WM_DISPLAYCHANGE:
            if (win->fullscreen && IsWindowVisible(hwnd) && !IsIconic(hwnd)) {
                cover_monitor(win, SWP_NOZORDER | SWP_NOACTIVATE);
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);

        case WM_SIZE: {
            const uint32_t w = LOWORD(lParam);
            const uint32_t h = HIWORD(lParam);
            // A hidden window only holds a pending mode; its raw size and state would overwrite the request.
            const bool visible = IsWindowVisible(hwnd) != FALSE;
            if (visible) {
                emit_state(win);
            }
            if (wParam == SIZE_MINIMIZED) {
                return 0;
            }
            if (!visible) {
                sync_hidden_client_size(win);
            } else if (w > 0 && h > 0) {
                report_client_size(win, w, h);
            }
            return 0;
        }

        case WM_DPICHANGED: {
            win->dpi_scale = static_cast<float>(LOWORD(wParam)) / 96.0f;
            const auto* suggested = reinterpret_cast<const RECT*>(lParam);
            DcompEvent ev{};
            ev.type = DCOMP_EVENT_DPI_CHANGED;
            ev.f0 = win->dpi_scale;
            const bool host_placing = win->host_placing;
            {
                // Size limits the host sets for the new scale apply to the rectangle below, not to the old size.
                HostPlacingScope placing(win);
                emit_event(win, ev);
            }
            if (!win->fullscreen && !host_placing) {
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
            const DWORD style = window_style(win);
            const UINT dpi = GetDpiForWindow(hwnd);
            if (win->min_width_px > 0 || win->min_height_px > 0) {
                const RECT rc = outer_rect_for_client(
                    win, static_cast<LONG>(win->min_width_px), static_cast<LONG>(win->min_height_px), style, dpi);
                if (win->min_width_px > 0)  mmi->ptMinTrackSize.x = rc.right - rc.left;
                if (win->min_height_px > 0) mmi->ptMinTrackSize.y = rc.bottom - rc.top;
            }
            if (win->max_width_px > 0 || win->max_height_px > 0) {
                const RECT rc = outer_rect_for_client(
                    win, static_cast<LONG>(win->max_width_px), static_cast<LONG>(win->max_height_px), style, dpi);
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
                emit_event(win, ev);
            }
            return 0;
        }

        case WM_MOUSEWHEEL:
        case WM_MOUSEHWHEEL: {
            POINT pt{GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam)};
            ScreenToClient(hwnd, &pt);
            const float delta = static_cast<float>(GET_WHEEL_DELTA_WPARAM(wParam)) / static_cast<float>(WHEEL_DELTA);
            const bool vertical = (msg == WM_MOUSEWHEEL);
            UINT units_per_notch = 3;
            SystemParametersInfoW(vertical ? SPI_GETWHEELSCROLLLINES : SPI_GETWHEELSCROLLCHARS, 0, &units_per_notch, 0);

            DcompEvent ev{};
            ev.type = DCOMP_EVENT_MOUSE_WHEEL;
            ev.modifiers = query_modifiers();
            ev.buttons_mask = buttons_mask_from_wparam(wParam);
            static_assert(static_cast<int32_t>(WHEEL_PAGESCROLL) == -1);
            ev.i1 = static_cast<int32_t>(units_per_notch);
            ev.f0 = static_cast<float>(pt.x);
            ev.f1 = static_cast<float>(pt.y);
            if (vertical) {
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
            if (wParam == VK_PROCESSKEY) {
                // Keystroke is being consumed by the active IMM32/TSF IME; do not forward as a normal Compose key.
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }
            const bool down = (msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN);
            const UINT scancode = (static_cast<UINT>(lParam) >> 16) & 0xFFu;
            const bool extended = ((lParam & (1LL << 24)) != 0);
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
            ev.i2 = loc;
            ev.i3 = down ? 1 : 0;
            ev.reserved = static_cast<uint64_t>(typed_cp);
            const bool consumed = emit_event(win, ev);

            // Forward only true OS window-menu system combos (Alt+F4, Alt+Space); avoid DefWindowProc
            // entering the hidden menu-bar modal loop on bare Alt or F10.
            if (msg == WM_SYSKEYDOWN && (wParam == VK_F4 || wParam == VK_SPACE)) {
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }
            // DefWindowProc turns browser/volume/media/launch keys into WM_APPCOMMAND for the shell. Applications
            // usually consume only the key-down, so its key-up is withheld as well.
            if (wParam >= VK_BROWSER_BACK && wParam <= VK_LAUNCH_APP2) {
                const bool withhold = consumed || (!down && win->consumed_shell_key == wParam);
                win->consumed_shell_key = (down && consumed) ? wParam : 0;
                if (!withhold) return DefWindowProcW(hwnd, msg, wParam, lParam);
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
            apply_ime_cursor_rect(win);
            return 0;
        }

        case WM_IME_COMPOSITION: {
            if (win->ime_suppress_callbacks) {
                win->ime_composing = false;
                return 0;
            }
            if (!win->ime_enabled || win->ime_session_id == 0) {
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }
            apply_ime_cursor_rect(win);
            if (lParam == 0) {
                const bool was_composing = win->ime_composing;
                win->ime_composing = false;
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

        case WM_IME_NOTIFY: {
            if (wParam == IMN_OPENCANDIDATE || wParam == IMN_CHANGECANDIDATE) {
                apply_ime_cursor_rect(win);
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);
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
            POINTER_INPUT_TYPE ptype = PT_POINTER;
            const bool type_known = GetPointerType(pointer_id, &ptype) != FALSE;
            // Windows may have forgotten a pointer that lost its capture; a missed cancel would leave it pressed.
            if (msg == WM_POINTERCAPTURECHANGED && (!type_known || ptype == PT_TOUCH)) {
                emit_simple(win, DCOMP_EVENT_POINTER_CANCEL);
                return 0;
            }
            if (msg != WM_POINTERCAPTURECHANGED && type_known && ptype == PT_TOUCH) {
                POINTER_TOUCH_INFO touch_info{};
                if (GetPointerTouchInfo(pointer_id, &touch_info)) {
                    if ((touch_info.pointerInfo.pointerFlags & POINTER_FLAG_CANCELED) != 0) {
                        emit_simple(win, DCOMP_EVENT_POINTER_CANCEL);
                        return 0;
                    }
                    if (msg == WM_POINTERDOWN && GetForegroundWindow() != hwnd) {
                        SetFocus(hwnd);
                    }
                    POINT pt = touch_info.pointerInfo.ptPixelLocation;
                    ScreenToClient(hwnd, &pt);
                    const float pressure = ((touch_info.touchMask & TOUCH_MASK_PRESSURE) != 0)
                        ? (static_cast<float>(touch_info.pressure) / 1024.0f)
                        : ((msg == WM_POINTERUP) ? 0.0f : 1.0f);

                    DcompEvent ev{};
                    ev.type = DCOMP_EVENT_POINTER_TOUCH;
                    ev.modifiers = query_modifiers();
                    ev.i0 = static_cast<int32_t>(pointer_id);
                    ev.i1 = (msg == WM_POINTERDOWN) ? 1 : ((msg == WM_POINTERUP) ? 3 : 2);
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

// Takes ownership of icon. The window must stop using the previous one before it is destroyed.
static void replace_icon(HWND hwnd, WPARAM which, HICON& current, HICON icon) {
    SendMessageW(hwnd, WM_SETICON, which, reinterpret_cast<LPARAM>(icon));
    if (current) DestroyIcon(current);
    current = icon;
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

extern "C" {

DCOMP_API DcompResult dcomp_window_create(const DcompWindowConfig* cfg, DcompWindow** out_win) {
    if (!cfg || !out_win || cfg->struct_size < sizeof(DcompWindowConfig)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (cfg->width_dp == 0 || cfg->height_dp == 0) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (cfg->initial_placement && !is_valid_placement(cfg->initial_placement)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_win = nullptr;

    if (!ensure_window_class_registered()) {
        return DCOMP_ERR_WIN32;
    }

    auto* win = new (std::nothrow) DcompWindow();
    if (!win) {
        return DCOMP_ERR_OUT_OF_MEMORY;
    }
    win->resizable = (cfg->resizable != 0);
    win->decorated = (cfg->decorated != 0);

    // A borderless window still needs WS_SYSMENU (window menu) and WS_MINIMIZEBOX (shell minimize commands).
    DWORD style = WS_SYSMENU | WS_MINIMIZEBOX;
    style |= win->decorated ? static_cast<DWORD>(WS_CAPTION) : WS_POPUP;
    if (win->decorated && win->resizable) {
        style |= WS_THICKFRAME | WS_MAXIMIZEBOX;
    }
    DWORD ex_style = WS_EX_NOREDIRECTIONBITMAP;
    if (cfg->always_on_top != 0) {
        ex_style |= WS_EX_TOPMOST;
    }

    // The UI thread stays per-monitor aware: a launcher manifest may have locked the process to System-Aware, and
    // every later geometry call on this thread has to use the same physical coordinates as the window.
    SetThreadDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);

    const auto outer_size = [&](UINT dpi) {
        const float scale = static_cast<float>(dpi) / 96.0f;
        RECT rc{
            0, 0,
            std::max<LONG>(1, static_cast<LONG>(cfg->width_dp * scale + 0.5f)),
            std::max<LONG>(1, static_cast<LONG>(cfg->height_dp * scale + 0.5f)),
        };
        AdjustWindowRectExForDpi(&rc, style, FALSE, ex_style, dpi);
        return SIZE{rc.right - rc.left, rc.bottom - rc.top};
    };

    const UINT initial_dpi = GetDpiForSystem();
    const SIZE initial_size = outer_size(initial_dpi);
    const bool has_x = (cfg->x != INT32_MIN);
    const bool has_y = (cfg->y != INT32_MIN);
    int x = CW_USEDEFAULT;
    int y = CW_USEDEFAULT;
    if (has_x && has_y) {
        x = cfg->x;
        y = cfg->y;
    } else if (!win->decorated) {
        // CW_USEDEFAULT means (0, 0) for WS_POPUP: center on the primary work area instead.
        const RECT work = monitor_info(MonitorFromPoint(POINT{0, 0}, MONITOR_DEFAULTTOPRIMARY)).rcWork;
        x = has_x ? cfg->x : work.left + std::max<LONG>(0, (work.right - work.left - initial_size.cx) / 2);
        y = has_y ? cfg->y : work.top + std::max<LONG>(0, (work.bottom - work.top - initial_size.cy) / 2);
    }

    HWND hwnd = CreateWindowExW(
        ex_style,
        kWindowClassName,
        cfg->title_utf16 ? reinterpret_cast<const wchar_t*>(cfg->title_utf16) : L"",
        style,
        x, y, initial_size.cx, initial_size.cy,
        nullptr, nullptr, GetModuleHandleW(nullptr), win
    );
    if (!hwnd) {
        delete win;
        return DCOMP_ERR_WIN32;
    }
    // Start with IMM32 dissociated so CJK IMEs do not intercept keyboard shortcuts when no text field is focused.
    ImmAssociateContextEx(hwnd, nullptr, 0);

    {
        HostPlacingScope placing(win);
        if (win->decorated && has_x != has_y) {
            RECT cur{};
            GetWindowRect(hwnd, &cur);
            SetWindowPos(hwnd, nullptr, has_x ? cfg->x : cur.left, has_y ? cfg->y : cur.top, 0, 0,
                         SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
        }
        const UINT dpi = GetDpiForWindow(hwnd);
        if (dpi != initial_dpi) {
            const SIZE size = outer_size(dpi);
            SetWindowPos(hwnd, nullptr, 0, 0, size.cx, size.cy, SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE);
        }
    }

    RECT created{};
    DcompResult res = get_windowed_rect(win, created) ? DCOMP_OK : DCOMP_ERR_WIN32;
    win->default_origin = POINT{created.left, created.top};
    if (res == DCOMP_OK && cfg->initial_placement) {
        res = restore_placement(win, *cfg->initial_placement);
    }
    win->dpi_scale = static_cast<float>(GetDpiForWindow(hwnd)) / 96.0f;
    sync_hidden_client_size(win);

    if (cfg->dark_titlebar != 0) {
        apply_dark_titlebar(hwnd, true);
    }
    if (res == DCOMP_OK) {
        // The swapchain is created at the final monitor, DPI and size.
        res = dcomp_graphics_init(win, g_state.prefer_warp);
    }
    if (res != DCOMP_OK) {
        dcomp_window_destroy(win);
        return res;
    }
    *out_win = win;
    return DCOMP_OK;
}

DCOMP_API void dcomp_window_destroy(DcompWindow* win) {
    if (!win) return;
    // Detach the window procedure first: nothing below may call back into the host.
    SetWindowLongPtrW(win->hwnd, GWLP_USERDATA, 0);
    dcomp_planes_orphan_all(win);
    dcomp_graphics_destroy(win);
    DestroyWindow(win->hwnd);
    if (win->icon_big) DestroyIcon(win->icon_big);
    if (win->icon_small) DestroyIcon(win->icon_small);
    delete win;
}

DCOMP_API void dcomp_window_show(DcompWindow* win, int32_t visible) {
    if (!win) return;
    const bool shown = IsWindowVisible(win->hwnd) != FALSE;
    if (visible && !shown) {
        show_in_mode(win, win->hidden_mode);
    } else if (!visible && shown) {
        win->hidden_mode = window_mode(win);
        ShowWindow(win->hwnd, SW_HIDE);
    }
}

DCOMP_API void dcomp_window_set_callbacks(DcompWindow* win, DcompEventCallback on_event, void* user_data) {
    if (!win) return;
    win->on_event = on_event;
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

    HANDLE handles[2]{};
    DWORD count = 0;
    const HANDLE removed = win->core.device_removed_event.get();
    if (removed) handles[count++] = removed;
    const HANDLE frame = wait_for_frame_latency ? win->frame_latency_waitable : nullptr;
    const DWORD frame_index = count;
    if (frame) handles[count++] = frame;

    const DWORD r = MsgWaitForMultipleObjectsEx(count, count ? handles : nullptr, timeout_ms, QS_ALLINPUT, MWMO_INPUTAVAILABLE);
    if (r == WAIT_FAILED) {
        return DCOMP_ERR_WIN32;
    }
    if (removed && r == WAIT_OBJECT_0) {
        return DCOMP_ERR_DEVICE_LOST;
    }
    // MWMO_INPUTAVAILABLE reports input even when the frame handle is signaled too, so poll it in that case. The
    // handle counts frame slots: a successful wait consumes one and must not be repeated.
    if (frame && out_frame_ready &&
        (r == WAIT_OBJECT_0 + frame_index ||
         (r == WAIT_OBJECT_0 + count && WaitForSingleObject(frame, 0) == WAIT_OBJECT_0))) {
        *out_frame_ready = 1;
    }
    return DCOMP_OK;
}

DCOMP_API void dcomp_window_wake(DcompWindow* win) {
    if (!win) return;
    if (!win->wake_pending.exchange(true, std::memory_order_acq_rel)) {
        if (!PostMessageW(win->hwnd, kWmAppWake, 0, 0)) {
            win->wake_pending.store(false, std::memory_order_release);
        }
    }
}

DCOMP_API void dcomp_window_set_title(DcompWindow* win, const uint16_t* utf16_title) {
    if (!win || !utf16_title) return;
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
    if (win->mouse_inside) {
        POINT pt{};
        if (GetCursorPos(&pt)) {
            LRESULT hit = SendMessageW(win->hwnd, WM_NCHITTEST, 0, MAKELPARAM(pt.x, pt.y));
            if (hit == HTCLIENT) {
                SetCursor(load_system_cursor(cursor_id));
            }
        }
    }
}

DCOMP_API void dcomp_window_set_placement_mode(DcompWindow* win, int32_t mode) {
    if (!win) return;
    apply_placement(win, nullptr, mode);
}

DCOMP_API void dcomp_window_set_always_on_top(DcompWindow* win, int32_t enabled) {
    if (!win) return;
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

    if (!win->host_placing && window_mode(win) == DCOMP_PLACEMENT_NORMAL) {
        const uint32_t clamped_w = clamp_dim(win->width_px, min_w, max_w);
        const uint32_t clamped_h = clamp_dim(win->height_px, min_h, max_h);
        if (clamped_w != win->width_px || clamped_h != win->height_px) {
            dcomp_window_set_bounds_px(win, INT32_MIN, INT32_MIN, clamped_w, clamped_h);
        }
    }
}

DCOMP_API void dcomp_window_set_dark_titlebar(DcompWindow* win, int32_t enabled) {
    if (!win) return;
    apply_dark_titlebar(win->hwnd, enabled != 0);
}

DCOMP_API DcompResult dcomp_window_set_icon_bgra(DcompWindow* win, int32_t icon_size, const uint8_t* bgra_pixels, uint32_t width, uint32_t height) {
    if (!win || !bgra_pixels ||
        width == 0 || height == 0 ||
        width > kMaxIconDimension || height > kMaxIconDimension ||
        icon_size < DCOMP_ICON_SIZE_BOTH || icon_size > DCOMP_ICON_SIZE_BIG) {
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
    HICON icon = CreateIconIndirect(&ii);

    DeleteObject(color_bmp);
    if (mask_bmp) DeleteObject(mask_bmp);
    if (!icon) {
        return DCOMP_ERR_WIN32;
    }

    if (icon_size == DCOMP_ICON_SIZE_BOTH) {
        // Each slot owns its handle, so that either can be replaced alone later.
        HICON small_icon = CopyIcon(icon);
        if (!small_icon) {
            DestroyIcon(icon);
            return DCOMP_ERR_WIN32;
        }
        replace_icon(win->hwnd, ICON_SMALL, win->icon_small, small_icon);
    }
    if (icon_size == DCOMP_ICON_SIZE_SMALL) {
        replace_icon(win->hwnd, ICON_SMALL, win->icon_small, icon);
    } else {
        replace_icon(win->hwnd, ICON_BIG, win->icon_big, icon);
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_get_placement(DcompWindow* win, DcompWindowPlacement* out_placement) {
    if (!win || !out_placement || out_placement->struct_size < sizeof(DcompWindowPlacement)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    RECT rect{};
    if (!get_windowed_rect(win, rect)) {
        return DCOMP_ERR_WIN32;
    }
    out_placement->x = rect.left;
    out_placement->y = rect.top;
    out_placement->width = rect.right - rect.left;
    out_placement->height = rect.bottom - rect.top;
    out_placement->mode = window_mode(win);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_set_placement(DcompWindow* win, const DcompWindowPlacement* placement) {
    if (!win || !is_valid_placement(placement)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    return restore_placement(win, *placement);
}

DCOMP_API DcompResult dcomp_window_set_bounds_px(DcompWindow* win, int32_t x, int32_t y, uint32_t width_px, uint32_t height_px) {
    if (!win || width_px == 0 || height_px == 0) {
        return DCOMP_ERR_INVALID_ARG;
    }
    const LONG width = static_cast<LONG>(clamp_dim(width_px, win->min_width_px, win->max_width_px));
    const LONG height = static_cast<LONG>(clamp_dim(height_px, win->min_height_px, win->max_height_px));
    const DWORD style = win->fullscreen ? win->windowed_style : window_style(win);
    const bool has_x = (x != INT32_MIN);
    const bool has_y = (y != INT32_MIN);
    const int32_t mode = window_mode(win);

    if (mode != DCOMP_PLACEMENT_NORMAL || IsZoomed(win->hwnd) || IsIconic(win->hwnd)) {
        RECT rect{};
        if (!get_windowed_rect(win, rect)) return DCOMP_ERR_WIN32;
        const POINT from = workspace_offset(MonitorFromRect(&rect, MONITOR_DEFAULTTONEAREST));
        OffsetRect(&rect, from.x, from.y); // screen coordinates until the target monitor is known
        if (has_x) rect.left = x;
        if (has_y) rect.top = y;
        rect.right = rect.left + width;
        rect.bottom = rect.top + height;
        const HMONITOR monitor = MonitorFromRect(&rect, MONITOR_DEFAULTTONEAREST);
        UINT dpi = 0;
        UINT dpi_y = 0;
        if (FAILED(GetDpiForMonitor(monitor, MDT_EFFECTIVE_DPI, &dpi, &dpi_y))) return DCOMP_ERR_WIN32;
        const RECT frame = outer_rect_for_client(win, width, height, style, dpi);
        const POINT offset = workspace_offset(monitor);
        rect.left += (has_x ? frame.left : 0) - offset.x;
        rect.top += (has_y ? frame.top : 0) - offset.y;
        rect.right = rect.left + (frame.right - frame.left);
        rect.bottom = rect.top + (frame.bottom - frame.top);
        return apply_placement(win, &rect, mode);
    }

    // The frame depends on the DPI of the monitor the window lands on: repeat once if the move changed it.
    HostPlacingScope placing(win);
    for (int pass = 0; pass < 2; ++pass) {
        const UINT dpi = GetDpiForWindow(win->hwnd);
        const RECT frame = outer_rect_for_client(win, width, height, style, dpi);
        RECT cur{};
        GetWindowRect(win->hwnd, &cur);
        if (!SetWindowPos(win->hwnd, nullptr,
                          has_x ? x + frame.left : cur.left,
                          has_y ? y + frame.top : cur.top,
                          frame.right - frame.left, frame.bottom - frame.top,
                          SWP_NOZORDER | SWP_NOACTIVATE)) {
            return DCOMP_ERR_WIN32;
        }
        if (GetDpiForWindow(win->hwnd) == dpi) break;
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
    if (!win) return DCOMP_ERR_INVALID_ARG;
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

DCOMP_API int32_t dcomp_clipboard_has_text(DcompWindow* win) {
    (void)win;
    return IsClipboardFormatAvailable(CF_UNICODETEXT) ? 1 : 0;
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
    if (!win || (!utf16_text && chars != 0)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    const size_t text_bytes = static_cast<size_t>(chars) * sizeof(wchar_t);
    HGLOBAL hmem = GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT, text_bytes + sizeof(wchar_t));
    if (!hmem) {
        return DCOMP_ERR_OUT_OF_MEMORY;
    }
    void* dst = GlobalLock(hmem);
    if (!dst) {
        GlobalFree(hmem);
        return DCOMP_ERR_WIN32;
    }
    if (text_bytes > 0) {
        std::memcpy(dst, utf16_text, text_bytes);
    }
    GlobalUnlock(hmem);

    if (!open_clipboard_with_retry(win->hwnd)) {
        GlobalFree(hmem);
        return DCOMP_ERR_WIN32;
    }
    const bool stored = EmptyClipboard() && SetClipboardData(CF_UNICODETEXT, hmem);
    CloseClipboard();
    if (!stored) {
        GlobalFree(hmem); // ownership moves to the system only on success
        return DCOMP_ERR_WIN32;
    }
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
    return win ? ptr_to_u64(win->hwnd) : 0;
}

DCOMP_API int32_t dcomp_window_bring_to_front(DcompWindow* win, const uint16_t* activation_token_utf16) {
    (void)activation_token_utf16;
    if (!win) return 0;
    dcomp_window_show(win, 1);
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
    return win ? 1 : 0;
}

// Posted, not sent: the modal move/size loop then runs from poll_events instead of inside the host's own call.
static void post_nc_drag(DcompWindow* win, WPARAM hit_test) {
    win->active_mouse_buttons = 0;
    ReleaseCapture();
    POINT pt{};
    GetCursorPos(&pt);
    PostMessageW(win->hwnd, WM_NCLBUTTONDOWN, hit_test, MAKELPARAM(pt.x, pt.y));
}

// Win32 starts moves and resizes from the cursor position, not from an input serial.
DCOMP_API void dcomp_window_set_active_gesture(DcompWindow*, int32_t, int32_t) {}

DCOMP_API void dcomp_window_begin_move(DcompWindow* win) {
    if (!win || win->fullscreen) return;
    post_nc_drag(win, HTCAPTION);
}

DCOMP_API void dcomp_window_begin_resize(DcompWindow* win, int32_t edge) {
    if (!win || win->fullscreen || !win->resizable) return;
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
    post_nc_drag(win, ht);
}

DCOMP_API void dcomp_window_show_window_menu(DcompWindow* win, int32_t x_px, int32_t y_px) {
    if (!win) return;
    win->active_mouse_buttons = 0;
    ReleaseCapture();
    PostMessageW(win->hwnd, kWmAppShowWindowMenu, 0, MAKELPARAM(x_px, y_px));
}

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
    const UINT dpi = win ? GetDpiForWindow(win->hwnd) : GetDpiForSystem();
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
    if (!win || !state || state->struct_size < sizeof(DcompImeState)) return;

    const bool want_enabled = ((state->flags & DCOMP_IME_STATE_ENABLED) != 0) && (state->session_id != 0);
    const bool want_active = want_enabled && (state->purpose != DCOMP_IME_PURPOSE_PASSWORD);
    const bool session_changed = (state->session_id != win->ime_session_id);

    if (!want_active) {
        if (win->ime_enabled || win->ime_composing) {
            cancel_win_ime_composition(win);
        }
        win->ime_enabled = false;
        win->ime_session_id = want_enabled ? state->session_id : 0;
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
        win->ime_session_id = state->session_id;
        if (!win->ime_enabled) {
            win->ime_enabled = true;
            ImmAssociateContextEx(win->hwnd, nullptr, IACE_DEFAULT);
        }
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
    if (!win) return;
    if (session_id != 0 && session_id != win->ime_session_id) return;
    cancel_win_ime_composition(win);
}

} // extern "C"
