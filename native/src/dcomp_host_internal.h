#pragma once

#include "dcomp_host.h"
#include "win_ime_echo.h"

#include <windows.h>
#include <windowsx.h>
#include <imm.h>
#include <dwmapi.h>
#include <d3d12.h>
#include <dxgi1_6.h>
#include <dxgidebug.h>
#include <dcomp.h>
#include <shellapi.h>
#include <wrl/client.h>

#include <atomic>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

using Microsoft::WRL::ComPtr;

constexpr uint32_t kSwapChainBufferCount = 3;
constexpr uint32_t kMaxFrameLatency = 2;
constexpr UINT kWmAppWake = WM_APP + 1;
constexpr uint32_t kMaxIconDimension = 4096;

enum class BackbufferState : uint8_t {
    FreshCommon = 0,          // GPU = COMMON/PRESENT, Skia tracked = COMMON (initial or post-resize)
    PreparedRT = 1,           // GPU = RENDER_TARGET, Skia tracked = RENDER_TARGET
    PresentedSkiaCachedRT = 2 // GPU = PRESENT, Skia tracked = RENDER_TARGET (needs PRESENT->RT before next draw)
};

struct DcompPrewarmedD3D12 {
    bool debug_layer{false};
    bool prefer_warp{false};
    bool is_warp{false};
    bool debug_layer_active{false};
    DcompResult result{DCOMP_ERR_D3D12};

    ComPtr<IDXGIFactory6> dxgi_factory;
    ComPtr<IDXGIAdapter1> adapter;
    std::wstring adapter_name;
    ComPtr<ID3D12Device> device;
    ComPtr<ID3D12Device> skia_device_proxy;
    ComPtr<ID3D12InfoQueue> info_queue;
    ComPtr<ID3D12CommandQueue> command_queue;
    ComPtr<ID3D12Fence> fence;
    HANDLE fence_event{nullptr};
    ComPtr<ID3D12CommandAllocator> pre_allocators[kSwapChainBufferCount];
    ComPtr<ID3D12CommandAllocator> post_allocators[kSwapChainBufferCount];
    ComPtr<ID3D12GraphicsCommandList> barrier_cmd_list;

    ~DcompPrewarmedD3D12() {
        reset();
    }

    void reset() {
        barrier_cmd_list.Reset();
        for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
            pre_allocators[i].Reset();
            post_allocators[i].Reset();
        }
        fence.Reset();
        if (fence_event) {
            CloseHandle(fence_event);
            fence_event = nullptr;
        }
        command_queue.Reset();
        skia_device_proxy.Reset();
        info_queue.Reset();
        device.Reset();
        adapter.Reset();
        dxgi_factory.Reset();
        adapter_name.clear();
    }
};

struct DcompGlobalState {
    std::mutex mutex;
    uint32_t init_refcount{0};
    std::atomic<bool> initialized{false};
    std::atomic<bool> debug_layer_enabled{false};
    std::atomic<bool> debug_layer_activated{false};
    std::atomic<bool> prefer_warp{false};
    std::atomic<uint32_t> debug_error_count{0};
    ATOM window_class_atom{0};
    std::atomic<uint64_t> plane_seq_gen{0};

    // Optional async D3D12 core pre-initialization state
    std::mutex prewarm_op_mutex;
    std::mutex prewarm_mutex;
    std::thread prewarm_thread;
    std::unique_ptr<DcompPrewarmedD3D12> prewarmed;

    ~DcompGlobalState() {
        // Guard against std::terminate during DLL_PROCESS_DETACH if a caller never invoked global_shutdown
        if (prewarm_thread.joinable()) {
            prewarm_thread.detach();
        }
    }
};

extern DcompGlobalState g_state;

inline uint64_t ptr_to_u64(const void* ptr) {
    return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(ptr));
}

template <typename T>
inline T* u64_to_ptr(uint64_t val) {
    return reinterpret_cast<T*>(static_cast<uintptr_t>(val));
}

struct DcompPlane {
    DcompWindow* owner{nullptr};
    DcompPlaneLayer layer{DCOMP_PLANE_UNDERLAY};
    int32_t z_order{0};
    uint64_t seq{0};
    bool visible{true};
    bool attached{false};
    bool has_bounds{false};
    float bounds_x{0.0f};
    float bounds_y{0.0f};
    float bounds_w{0.0f};
    float bounds_h{0.0f};
    float clip_l{0.0f};
    float clip_t{0.0f};
    float clip_r{0.0f};
    float clip_b{0.0f};
    ComPtr<IDCompositionVisual2> visual;
    ComPtr<IUnknown> content_swapchain;
    ComPtr<IDCompositionVisual> child_visual;
};

struct DcompWindow {
    HWND hwnd{nullptr};
    std::atomic<HWND> wake_hwnd{nullptr};
    std::atomic<bool> wake_pending{false};
    DWORD ui_thread_id{0};
    bool owns_thread_com{false};
    uint32_t width_px{1};
    uint32_t height_px{1};
    uint32_t swapchain_width_px{0};
    uint32_t swapchain_height_px{0};
    float dpi_scale{1.0f};
    bool resizable{true};
    bool decorated{true};
    bool debug_layer{false};
    bool debug_layer_active{false};
    bool prefer_warp{false};
    bool is_warp{false};
    bool mouse_inside{false};
    bool in_size_move{false};
    bool fullscreen{false};
    bool closing{false};
    int32_t pending_hidden_show_mode{DCOMP_PLACEMENT_NORMAL};
    LONG default_origin_x{0};
    LONG default_origin_y{0};
    bool has_default_origin{false};
    int32_t cursor_id{DCOMP_CURSOR_ARROW};
    uint32_t min_width_px{0};
    uint32_t min_height_px{0};
    uint32_t max_width_px{0};
    uint32_t max_height_px{0};
    wchar_t high_surrogate{0};
    uint32_t active_mouse_buttons{0};

    // Pre-TranslateMessage key-down character capture (preserves composed dead-key parity on WM_KEYDOWN)
    bool has_pre_translated_keydown{false};
    WPARAM pre_translated_keydown_vk{0};
    uint32_t pre_translated_keydown_cp{0};

    // Saved window state for clean fullscreen restore (even from maximized/minimized)
    DWORD saved_style{0};
    DWORD saved_ex_style{0};
    WINDOWPLACEMENT saved_placement{};
    bool has_saved_placement{false};

    // Custom HICONs owned by window
    HICON icon_big{nullptr};
    HICON icon_small{nullptr};

    // Callbacks
    DcompEventCallback on_event{nullptr};
    DcompSyncResizeCallback on_sync_resize{nullptr};
    void* user_data{nullptr};
    DcompImeCallback on_ime{nullptr};
    void* ime_user_data{nullptr};
    bool ime_enabled{false};
    bool ime_composing{false};
    bool ime_suppress_callbacks{false};
    uint64_t ime_session_id{0};
    int32_t ime_purpose{DCOMP_IME_PURPOSE_NORMAL};
    RECT ime_cursor_rect{0, 0, 1, 20};
    bool has_ime_cursor_rect{false};
    WinImeCharEchoMatcher ime_char_echo;

    // DXGI / D3D12
    ComPtr<IDXGIFactory6> dxgi_factory;
    ComPtr<IDXGIAdapter1> adapter;
    std::wstring adapter_name;
    ComPtr<ID3D12Device> device;
    ComPtr<ID3D12Device> skia_device_proxy;
    ComPtr<ID3D12InfoQueue> info_queue;
    ComPtr<ID3D12CommandQueue> command_queue;
    ComPtr<IDXGISwapChain3> swap_chain;
    HANDLE frame_latency_waitable{nullptr};
    ComPtr<ID3D12Resource> backbuffers[kSwapChainBufferCount];
    BackbufferState backbuffer_states[kSwapChainBufferCount]{};

    // Lightweight command lists solely for PRESENT <-> RENDER_TARGET barriers around Skia
    ComPtr<ID3D12CommandAllocator> pre_allocators[kSwapChainBufferCount];
    ComPtr<ID3D12CommandAllocator> post_allocators[kSwapChainBufferCount];
    ComPtr<ID3D12GraphicsCommandList> barrier_cmd_list;

    ComPtr<ID3D12Fence> fence;
    HANDLE fence_event{nullptr};
    uint64_t fence_value{0};
    uint64_t backbuffer_fence_values[kSwapChainBufferCount]{};
    std::atomic<uint64_t> present_count{0};

    // DirectComposition
    ComPtr<IDCompositionDesktopDevice> dcomp_device;
    ComPtr<IDCompositionTarget> dcomp_target;
    ComPtr<IDCompositionVisual2> root_visual;
    ComPtr<IDCompositionVisual2> underlay_root_visual;
    ComPtr<IDCompositionVisual2> compose_visual;
    ComPtr<IDCompositionVisual2> overlay_root_visual;

    // Planes owned by callers, tracked for z-ordering & safe teardown
    std::vector<DcompPlane*> underlay_planes;
    std::vector<DcompPlane*> overlay_planes;
};

// A synthetic underlay's GPU and DXGI work (recording, Present, ResizeBuffers, waiting for its queue, releasing its
// objects) runs on its own thread, which no caller waits for without a bound: Present may wait for the window's
// message thread, and its queue for DWM, which on WARP may give no buffer back until the window shows. Callers only
// post requests under mutex.
struct DcompSyntheticUnderlay {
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
    DcompResult resize_result{DCOMP_OK};
    DcompResult failed{DCOMP_OK};   // the surface can't render any more (device lost, buffers lost): every call
    DcompResult reported{DCOMP_OK}; // an error the thread hit that no caller saw yet: the next call returns it once
    bool working{false};            // the thread is in a step that calls DXGI (Present, ResizeBuffers)
    uint64_t submitted{0};          // fence_value after the thread's last step
    bool untracked_work{false};     // untracked after the thread's last step
    bool counted{false};            // counted in the retained surfaces (under the library's retention mutex)
    std::atomic<uint64_t> present_count{0};

    // The surface's thread's own (create's before the thread starts).
    ComPtr<ID3D12Device> device;
    ComPtr<ID3D12CommandQueue> command_queue;
    ComPtr<ID3D12CommandAllocator> allocators[kSwapChainBufferCount];
    ComPtr<ID3D12GraphicsCommandList> cmd_list;
    ComPtr<ID3D12DescriptorHeap> rtv_heap;
    UINT rtv_descriptor_size{0};
    ComPtr<IDXGISwapChain3> swap_chain;
    ComPtr<ID3D12Resource> backbuffers[kSwapChainBufferCount];
    ComPtr<ID3D12Fence> fence;
    HANDLE fence_event{nullptr};
    uint64_t fence_value{0};        // the last value the queue was asked to signal
    uint64_t backbuffer_fence_values[kSwapChainBufferCount]{};
    bool untracked{false};          // work was submitted whose Signal failed: no fence value covers it yet
    uint64_t armed{0};              // the one fence value fence_event is registered for (0: none)
    uint32_t width{1};
    uint32_t height{1};
    // WARP: DWM gives a buffer back only once the window is shown and not minimized, so frames wait for that.
    HWND hold_until_visible{nullptr};
    HMODULE module{nullptr};        // the reference to this library the thread holds until it exits
};

#ifdef DCOMP_SYNTH_TEST_HOOKS
// Test seams for the synthetic underlay, compiled into the native test's copy of it only (null: the real call runs).
struct DcompSynthTestHooks {
    std::atomic<HRESULT (*)(ID3D12CommandQueue* queue, ID3D12Fence* fence, UINT64 value)> signal{nullptr};
    std::atomic<HRESULT (*)(IDXGISwapChain3* swap_chain)> present{nullptr};
    std::atomic<HRESULT (*)(IDXGISwapChain3* swap_chain, UINT width, UINT height)> resize{nullptr};
};
extern DcompSynthTestHooks g_synth_test_hooks;
#endif

// Destroyed synthetic underlays with work in flight (in a DXGI call, or submitted and not yet run) keep their objects;
// while this many do, in the whole library, create fails (DCOMP_ERR_OUT_OF_MEMORY) until one is released.
constexpr uint32_t kSynthMaxRetaining = 4;

// Waits up to timeout_ms for every destroyed synthetic underlay to have released its objects; false on timeout.
bool dcomp_synth_underlays_wait_released(uint32_t timeout_ms);

// Internal graphics helpers (dcomp_graphics.cpp / dcomp_skia_device_proxy.cpp)
ID3D12Device* dcomp_create_skia_device_proxy(ID3D12Device* real_device);
DcompResult dcomp_graphics_init(DcompWindow* win);
void dcomp_graphics_destroy(DcompWindow* win);
DcompResult dcomp_graphics_acquire_backbuffers(DcompWindow* win);
void dcomp_graphics_release_backbuffers(DcompWindow* win);
uint32_t dcomp_graphics_drain_info_queue(DcompWindow* win);
bool dcomp_is_device_lost_hr(HRESULT hr);

// Internal plane helpers (dcomp_planes.cpp)
void dcomp_planes_detach_all(DcompWindow* win, bool clear_cross_device_content);
void dcomp_planes_orphan_all(DcompWindow* win);
DcompResult dcomp_planes_rebuild_visual_tree(DcompWindow* win);
