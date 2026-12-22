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

// All int32_t results: 0 = OK, 1 = failure, 2 = GPU device lost.
#ifdef _WIN32
// device = ID3D12Device* (borrowed; AddRef'd until destroy). Attach dcomp_synth_get_swapchain() to a plane.
DCOMP_TESTKIT_API int32_t  dcomp_synth_create(uint64_t device, uint32_t width, uint32_t height, DcompSynth** out);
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
