#pragma once

// The synthetic underlay's internals, shared by its implementation and its native test only.

#include "dcomp_testkit.h"

#include <windows.h>
#include <d3d12.h>
#include <dxgi1_4.h>
#include <wrl/client.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>

constexpr int32_t kSynthOk = 0;
constexpr int32_t kSynthFailed = 1;
constexpr int32_t kSynthDeviceLost = 2;
constexpr int32_t kSynthTooManyRetained = 3;

constexpr uint32_t kSynthBufferCount = 3;

// Destroyed surfaces with work in flight (in a DXGI call, or submitted and not yet run) keep their objects; while this
// many do, in the whole library, create fails (kSynthTooManyRetained) until one is released.
constexpr uint32_t kSynthMaxRetained = 4;

// A surface's GPU and DXGI work (recording, Present, ResizeBuffers, waiting for its queue, releasing its objects) runs
// on its own thread, which no caller waits for without a bound: Present may wait for the window's message thread, and
// the queue for DWM, which on WARP may give no buffer back until the window shows. Callers only post requests under
// mutex.
struct DcompSynth {
    // Shared with callers, under mutex.
    std::mutex mutex;
    std::condition_variable resized_cv;
    HANDLE wake_event{nullptr};     // set under mutex for each request
    bool closed{false};             // destroy: no more work; the thread releases everything once the queue ran
    bool frame_requested{false};
    float phase_seconds{0.0f};      // the latest frame's phase, drawn again after a resize
    uint32_t want_width{1};         // the latest size asked for
    uint32_t want_height{1};
    uint32_t have_width{1};         // the buffers' size
    uint32_t have_height{1};
    uint64_t resize_requested{0};   // resize calls so far
    uint64_t resize_done{0};        // the resize calls applied (or given up) so far
    uint64_t resize_shown{0};       // the resize calls whose size a frame was presented at (or tried) so far
    int32_t resize_result{kSynthOk};
    int32_t failed{kSynthOk};       // the surface can't render any more (device lost, buffers lost): every call
    int32_t reported{kSynthOk};     // an error the thread hit that no caller saw yet: the next call returns it once
    bool working{false};            // the thread is in a step that calls DXGI (Present, ResizeBuffers)
    uint64_t submitted{0};          // fence_value after the thread's last step
    bool untracked_work{false};     // untracked after the thread's last step
    bool counted{false};            // counted among the retained surfaces (under the library's retention mutex)
    std::atomic<uint64_t> present_count{0};
    HANDLE thread{nullptr};         // destroy's: it waits for the thread, bounded, and closes the handle

    // The surface's thread's own (create's before the thread starts).
    Microsoft::WRL::ComPtr<ID3D12Device> device;
    Microsoft::WRL::ComPtr<ID3D12CommandQueue> command_queue;
    Microsoft::WRL::ComPtr<ID3D12CommandAllocator> allocators[kSynthBufferCount];
    Microsoft::WRL::ComPtr<ID3D12GraphicsCommandList> cmd_list;
    Microsoft::WRL::ComPtr<ID3D12DescriptorHeap> rtv_heap;
    UINT rtv_descriptor_size{0};
    Microsoft::WRL::ComPtr<IDXGISwapChain3> swap_chain;
    Microsoft::WRL::ComPtr<ID3D12Resource> backbuffers[kSynthBufferCount];
    Microsoft::WRL::ComPtr<ID3D12Fence> fence;
    HANDLE fence_event{nullptr};
    uint64_t fence_value{0};        // the last value the queue was asked to signal
    uint64_t backbuffer_fence_values[kSynthBufferCount]{};
    bool untracked{false};          // work was submitted whose Signal failed: no fence value covers it yet
    uint64_t armed{0};              // the one fence value fence_event is registered for (0: none)
    uint32_t width{1};
    uint32_t height{1};
    // WARP: DWM gives a buffer back only once the window is shown and not minimized, so frames wait for that.
    HWND hold_until_visible{nullptr};
    HMODULE module{nullptr};        // the reference to this library the thread holds until it exits
};

#ifdef DCOMP_SYNTH_TEST_HOOKS
// Test seams, compiled into the native test's copy only (null: the real call runs).
struct DcompSynthTestHooks {
    std::atomic<HRESULT (*)(ID3D12CommandQueue* queue, ID3D12Fence* fence, UINT64 value)> signal{nullptr};
    std::atomic<HRESULT (*)(IDXGISwapChain3* swap_chain)> present{nullptr};
    std::atomic<HRESULT (*)(IDXGISwapChain3* swap_chain, UINT width, UINT height)> resize{nullptr};
};
extern DcompSynthTestHooks g_synth_test_hooks;
#endif
