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

struct DcompSyntheticUnderlay {
    std::mutex mutex;
    ComPtr<ID3D12Device> device;
    ComPtr<IDXGIFactory6> dxgi_factory;
    ComPtr<ID3D12CommandQueue> command_queue;
    ComPtr<ID3D12CommandAllocator> allocators[kSwapChainBufferCount];
    ComPtr<ID3D12GraphicsCommandList> cmd_list;
    ComPtr<ID3D12DescriptorHeap> rtv_heap;
    UINT rtv_descriptor_size{0};
    ComPtr<IDXGISwapChain3> swap_chain;
    ComPtr<ID3D12Resource> backbuffers[kSwapChainBufferCount];
    ComPtr<ID3D12Fence> fence;
    HANDLE fence_event{nullptr};
    uint64_t fence_value{0};
    uint64_t backbuffer_fence_values[kSwapChainBufferCount]{};
    uint32_t width{1};
    uint32_t height{1};
    // A resize that waits for the queue to go idle (0 = none): applied by resize or a later render_frame.
    uint32_t pending_width{0};
    uint32_t pending_height{0};
    float last_phase_seconds{0.0f};
    std::atomic<uint64_t> present_count{0};
};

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
