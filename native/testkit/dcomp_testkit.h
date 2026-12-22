#pragma once

// Demo/verification content producer. Built as a separate library (dcomp_testkit), used only by :testkit
// (sample + harness), never published. It uses nothing but the handles the host exposes to any external renderer.

#include <stdint.h>

#ifdef _WIN32
#  ifdef DCOMP_TESTKIT_BUILDING
#    define DCOMP_TESTKIT_API __declspec(dllexport)
#  else
#    define DCOMP_TESTKIT_API __declspec(dllimport)
#  endif
#else
#  define DCOMP_TESTKIT_API __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

typedef struct DcompSynth DcompSynth;

// All int32_t results: 0 = OK, 1 = failure, 2 = GPU device lost, 3 = too many destroyed synths still hold work (Windows).
// No call on a synth may run concurrently with its destroy, or follow it.
#ifdef _WIN32
// device = ID3D12Device* (AddRef'd until released). Attach dcomp_synth_get_swapchain() to a plane. All GPU work runs on a
// thread of the synth's own, so no call waits for the GPU or DWM without a bound:
// - render_frame asks for a frame and returns at once: 0 means the request was taken. A frame that can't be presented yet
//   is replaced by the next one asked for. On WARP, DWM takes no buffer from a window that hasn't shown, so frames wait
//   until hwnd (0: never wait) is visible and not minimized. get_present_count counts actual presents.
// - resize waits 100 ms at most for the new size and its first frame; past that the synth applies the latest size itself
//   once its earlier frames ran. Either way it presents its latest frame at the new size with no further call.
// - destroy waits 500 ms at most for the synth to release every object, and not at all for frames DWM won't take from a
//   hidden WARP window. The rest is released once the queue ran or the device is lost. While 4 destroyed synths hold work
//   in flight, create returns 3. Each synth's thread keeps this library loaded until it ends.
// - An error the thread hit is returned by the next render_frame or resize, a fatal one by every later call.
DCOMP_TESTKIT_API int32_t  dcomp_synth_create(
    uint64_t hwnd, uint64_t device, uint32_t width, uint32_t height, DcompSynth** out);
DCOMP_TESTKIT_API uint64_t dcomp_synth_get_swapchain(DcompSynth* synth);
// Captures the DWM-composited client area of hwnd as tightly packed BGRA8.
DCOMP_TESTKIT_API int32_t  dcomp_capture_client_bgra(
    uint64_t hwnd, uint8_t* out_bgra, uint32_t buf_bytes, uint32_t* out_width, uint32_t* out_height);
#else
// display = wl_display*, surface = wl_surface* from dcomp_plane_get_native_visual. Renders wl_shm buffers on a
// private event queue; the synth is the only committer of `surface`.
DCOMP_TESTKIT_API int32_t  dcomp_synth_create(uint64_t display, uint64_t surface, uint32_t width, uint32_t height, DcompSynth** out);
#endif

DCOMP_TESTKIT_API void     dcomp_synth_destroy(DcompSynth* synth);
DCOMP_TESTKIT_API int32_t  dcomp_synth_resize(DcompSynth* synth, uint32_t width, uint32_t height);
DCOMP_TESTKIT_API int32_t  dcomp_synth_render_frame(DcompSynth* synth, float phase_seconds);
DCOMP_TESTKIT_API uint64_t dcomp_synth_get_present_count(DcompSynth* synth);

#ifdef __cplusplus
}
#endif
