#include "dcomp_testkit.h"

#include <windows.h>

#include <cstdint>
#include <cstring>

namespace {

constexpr int32_t kOk = 0;
constexpr int32_t kFailed = 1;

struct ScreenDc {
    HDC dc{GetDC(nullptr)};
    ~ScreenDc() { if (dc) ReleaseDC(nullptr, dc); }
};

} // namespace

extern "C" {

DCOMP_TESTKIT_API int32_t dcomp_capture_client_bgra(
    uint64_t hwnd_val,
    uint8_t* out_bgra,
    uint32_t buf_bytes,
    uint32_t* out_width,
    uint32_t* out_height
) {
    HWND hwnd = reinterpret_cast<HWND>(static_cast<uintptr_t>(hwnd_val));
    RECT rc{};
    POINT origin{0, 0};
    if (!out_width || !out_height || !GetClientRect(hwnd, &rc) || rc.right <= 0 || rc.bottom <= 0 ||
        !ClientToScreen(hwnd, &origin)) {
        return kFailed;
    }
    *out_width = static_cast<uint32_t>(rc.right);
    *out_height = static_cast<uint32_t>(rc.bottom);
    const uint64_t needed = static_cast<uint64_t>(rc.right) * static_cast<uint64_t>(rc.bottom) * 4u;
    if (!out_bgra || buf_bytes < needed) return kFailed; // the size is still reported, so callers can probe

    ScreenDc screen;
    if (!screen.dc) return kFailed;
    HDC mem_dc = CreateCompatibleDC(screen.dc);
    if (!mem_dc) return kFailed;

    BITMAPINFO bmi{};
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = rc.right;
    bmi.bmiHeader.biHeight = -rc.bottom; // top-down
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;
    void* bits = nullptr;
    HBITMAP dib = CreateDIBSection(screen.dc, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
    int32_t res = kFailed;
    if (dib) {
        HGDIOBJ previous = SelectObject(mem_dc, dib);
        if (BitBlt(mem_dc, 0, 0, rc.right, rc.bottom, screen.dc, origin.x, origin.y, SRCCOPY | CAPTUREBLT)) {
            GdiFlush();
            std::memcpy(out_bgra, bits, static_cast<size_t>(needed));
            res = kOk;
        }
        SelectObject(mem_dc, previous);
        DeleteObject(dib);
    }
    DeleteDC(mem_dc);
    return res;
}

} // extern "C"
