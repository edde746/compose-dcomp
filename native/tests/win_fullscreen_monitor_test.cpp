// The monitor a fullscreen window covers and the rectangle it returns to, with a second monitor beside the real one. The
// window is real and Windows moves, minimizes and restores it; only the monitor lookups of dcomp_window.cpp know the
// second monitor.
// Exits 77 (CTest's skip) in a session without a desktop (a service's, session 0).

#include "dcomp_host_internal.h"

#include <algorithm>
#include <cstdio>

namespace {

const HMONITOR kSecond = reinterpret_cast<HMONITOR>(static_cast<INT_PTR>(-2));
constexpr RECT kLeftRect{-1920, 0, 0, 1200};
constexpr UINT kRealDpi = 96;
RECT g_second_rect = kLeftRect;
bool g_second_connected = true;
UINT g_second_dpi = kRealDpi;

LONGLONG overlap(const RECT& a, const RECT& b) {
    RECT common{};
    if (!IntersectRect(&common, &a, &b)) return 0;
    return static_cast<LONGLONG>(common.right - common.left) * (common.bottom - common.top);
}

LONGLONG squared_distance(const RECT& a, const RECT& b) {
    const LONGLONG dx = std::max<LONGLONG>({0, a.left - b.right, b.left - a.right});
    const LONGLONG dy = std::max<LONGLONG>({0, a.top - b.bottom, b.top - a.bottom});
    return dx * dx + dy * dy;
}

HMONITOR real_monitor() {
    return MonitorFromPoint(POINT{0, 0}, MONITOR_DEFAULTTOPRIMARY);
}

RECT real_rect() {
    MONITORINFO info{};
    info.cbSize = sizeof(info);
    GetMonitorInfoW(real_monitor(), &info);
    return info.rcMonitor;
}

bool on_real_screen(HWND hwnd) {
    return MonitorFromWindow(hwnd, MONITOR_DEFAULTTONULL) != nullptr;
}

HMONITOR test_monitor_from_rect(const RECT* rect, DWORD flags) {
    const RECT real = real_rect();
    const LONGLONG on_second = g_second_connected ? overlap(*rect, g_second_rect) : 0;
    const LONGLONG on_real = overlap(*rect, real);
    if (on_second > 0 || on_real > 0) return on_second > on_real ? kSecond : real_monitor();
    if (flags == MONITOR_DEFAULTTONULL) return nullptr;
    const bool second_nearer = flags == MONITOR_DEFAULTTONEAREST && g_second_connected &&
                               squared_distance(*rect, g_second_rect) < squared_distance(*rect, real);
    return second_nearer ? kSecond : real_monitor();
}

HMONITOR test_monitor_from_point(POINT point, DWORD flags) {
    const RECT pixel{point.x, point.y, point.x + 1, point.y + 1};
    return test_monitor_from_rect(&pixel, flags);
}

HMONITOR test_monitor_from_window(HWND hwnd, DWORD flags) {
    RECT rect{};
    WINDOWPLACEMENT placement{};
    placement.length = sizeof(placement);
    if (IsIconic(hwnd) && GetWindowPlacement(hwnd, &placement)) {
        rect = placement.rcNormalPosition; // as Windows does for a minimized window
    } else {
        GetWindowRect(hwnd, &rect);
    }
    return test_monitor_from_rect(&rect, flags);
}

BOOL test_get_monitor_info(HMONITOR monitor, MONITORINFO* info) {
    if (monitor != kSecond) return GetMonitorInfoW(monitor, info);
    info->rcMonitor = g_second_rect;
    info->rcWork = g_second_rect;
    info->dwFlags = 0;
    return TRUE;
}

HRESULT test_get_dpi_for_monitor(HMONITOR monitor, MONITOR_DPI_TYPE, UINT* x, UINT* y) {
    *x = *y = (monitor == kSecond) ? g_second_dpi : kRealDpi;
    return S_OK;
}

}  // namespace

#define MonitorFromPoint test_monitor_from_point
#define MonitorFromRect test_monitor_from_rect
#define MonitorFromWindow test_monitor_from_window
#define GetMonitorInfoW test_get_monitor_info
#define GetDpiForMonitor test_get_dpi_for_monitor
#include "../src/dcomp_window.cpp"

namespace {

void require_rect(const char* what, const RECT& actual, const RECT& expected) {
    if (EqualRect(&actual, &expected)) return;
    std::printf("FAIL: %s: expected %ld,%ld,%ld,%ld, got %ld,%ld,%ld,%ld\n", what,
                expected.left, expected.top, expected.right, expected.bottom,
                actual.left, actual.top, actual.right, actual.bottom);
    std::fflush(stdout);
    TerminateProcess(GetCurrentProcess(), 1);
}

void require(const char* what, bool ok) {
    if (ok) return;
    std::printf("FAIL: %s\n", what);
    std::fflush(stdout);
    TerminateProcess(GetCurrentProcess(), 1);
}

RECT window_rect(const DcompWindow* win) {
    RECT rect{};
    GetWindowRect(win->hwnd, &rect);
    return rect;
}

RECT return_rect(DcompWindow* win) {
    DcompWindowPlacement placement{};
    placement.struct_size = sizeof(placement);
    require("dcomp_window_get_placement", dcomp_window_get_placement(win, &placement) == DCOMP_OK);
    return RECT{placement.x, placement.y, placement.x + placement.width, placement.y + placement.height};
}

void place(DcompWindow* win, const RECT& rect, int32_t mode) {
    const DcompWindowPlacement placement{
        sizeof(DcompWindowPlacement), rect.left, rect.top, rect.right - rect.left, rect.bottom - rect.top, mode};
    require("dcomp_window_set_placement", dcomp_window_set_placement(win, &placement) == DCOMP_OK);
}

// Another place at a size that isn't the monitor's.
void shell_move(const DcompWindow* win, LONG x, LONG y) {
    SetWindowPos(win->hwnd, nullptr, x, y, 800, 600, SWP_NOZORDER | SWP_NOACTIVATE);
}

// As Win+Shift+Arrow does: another place at the size the window has.
void shell_move_at_size(const DcompWindow* win, LONG x, LONG y) {
    const RECT rect = window_rect(win);
    SetWindowPos(win->hwnd, nullptr, x, y, rect.right - rect.left, rect.bottom - rect.top, SWP_NOZORDER | SWP_NOACTIVATE);
}

void check_minimize_and_restore(DcompWindow* win, UINT second_dpi) {
    g_second_dpi = second_dpi;
    const RECT windowed{200, 150, 840, 550};
    place(win, windowed, DCOMP_PLACEMENT_NORMAL);
    const RECT before = window_rect(win);
    dcomp_window_set_placement_mode(win, DCOMP_PLACEMENT_FULLSCREEN);
    for (int i = 0; i < 2; ++i) {
        ShowWindow(win->hwnd, SW_MINIMIZE);
        require("the window is minimized", IsIconic(win->hwnd) != FALSE);
        ShowWindow(win->hwnd, SW_RESTORE);
        require_rect("the restored window covers its monitor", window_rect(win), real_rect());
        require_rect("the rectangle to return to after a restore", return_rect(win), windowed);
    }
    dcomp_window_set_placement_mode(win, DCOMP_PLACEMENT_NORMAL);
    require_rect("the window after fullscreen", window_rect(win), before);
}

void check_move_and_removal(DcompWindow* win) {
    g_second_dpi = 144;
    place(win, RECT{200, 150, 840, 550}, DCOMP_PLACEMENT_FULLSCREEN);
    shell_move(win, -1800, 60);
    require_rect("the moved window covers the other monitor", window_rect(win), kLeftRect);
    const RECT moved{-1920 + 300, 225, -1920 + 300 + 960, 225 + 600};
    require_rect("the rectangle to return to moves along at the other scale", return_rect(win), moved);

    // Without the monitor the rectangle is outside the screen until fullscreen ends.
    g_second_connected = false;
    shell_move(win, 60, 40);
    require_rect("the window covers the remaining monitor", window_rect(win), real_rect());
    dcomp_window_set_placement_mode(win, DCOMP_PLACEMENT_NORMAL);
    require("the window is on the screen after its monitor was removed", on_real_screen(win->hwnd));
    g_second_connected = true;
}

void check_already_there(DcompWindow* win) {
    g_second_dpi = 144;
    place(win, RECT{200, 150, 840, 550}, DCOMP_PLACEMENT_FULLSCREEN);
    const RECT on_left{-1500, 100, -860, 500};
    place(win, on_left, DCOMP_PLACEMENT_FULLSCREEN);
    shell_move(win, -1800, 60);
    require_rect("a rectangle already on the other monitor", return_rect(win), on_left);
}

// To a monitor of half the real one's size and back. On the left the window at its old size still overlaps the larger
// monitor the most.
void check_move_between_sizes(DcompWindow* win, bool on_left) {
    g_second_dpi = kRealDpi;
    const RECT real = real_rect();
    const LONG width = (real.right - real.left) / 2;
    const LONG height = (real.bottom - real.top) / 2;
    const LONG left = on_left ? real.left - width : real.right;
    g_second_rect = RECT{left, real.top, left + width, real.top + height};
    const RECT windowed{real.left + 20, real.top + 30, real.left + 320, real.top + 230};
    place(win, windowed, DCOMP_PLACEMENT_FULLSCREEN);

    shell_move_at_size(win, real.left - 8, real.top);
    require_rect("a small move stays on its monitor", window_rect(win), real);
    shell_move_at_size(win, left, real.top);
    require_rect("the window from the larger monitor covers the smaller one", window_rect(win), g_second_rect);
    const RECT moved{left + 20, windowed.top, left + 320, windowed.bottom};
    require_rect("the rectangle to return to on the smaller monitor", return_rect(win), moved);
    shell_move_at_size(win, real.left, real.top);
    require_rect("the window from the smaller monitor covers the larger one", window_rect(win), real);
    require_rect("the rectangle to return to on the larger monitor", return_rect(win), windowed);
    g_second_rect = kLeftRect;
}

}  // namespace

int main() {
    DWORD session = 0;
    if (ProcessIdToSessionId(GetCurrentProcessId(), &session) && session == 0) {
        std::printf("SKIPPED: this session (0) has no desktop\n");
        return 77;
    }
    require("dcomp_global_init", dcomp_global_init(DCOMP_HOST_ABI_VERSION, DCOMP_INIT_FLAG_PREFER_WARP) == DCOMP_OK);
    DcompWindowConfig config{};
    config.struct_size = sizeof(config);
    config.width_dp = 640;
    config.height_dp = 400;
    config.x = INT32_MIN;
    config.y = INT32_MIN;
    config.resizable = 1;
    config.decorated = 1;
    DcompWindow* win = nullptr;
    require("dcomp_window_create", dcomp_window_create(&config, &win) == DCOMP_OK);
    dcomp_window_show(win, 1);

    check_minimize_and_restore(win, kRealDpi);
    check_minimize_and_restore(win, 144);
    check_move_and_removal(win);
    check_already_there(win);
    check_move_between_sizes(win, true);
    check_move_between_sizes(win, false);

    dcomp_window_destroy(win);
    dcomp_global_shutdown();
    std::printf("PASS\n");
    return 0;
}
