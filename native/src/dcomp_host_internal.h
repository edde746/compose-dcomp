#pragma once

#include "dcomp_host.h"

#include <windows.h>
#include <windowsx.h>
#include <imm.h>
#include <dwmapi.h>
#include <d3d12.h>
#include <dxgi1_4.h>
#include <dxgidebug.h>
#include <dcomp.h>
#include <shellapi.h>
#include <shellscalingapi.h>
#include <wrl/client.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <thread>
#include <vector>

using Microsoft::WRL::ComPtr;

constexpr uint32_t kSwapChainBufferCount = 3;
constexpr uint32_t kMaxFrameLatency = 2;
constexpr UINT kWmAppWake = WM_APP + 1;
constexpr UINT kWmAppShowWindowMenu = WM_APP + 2; // lParam = client coordinates
constexpr uint32_t kMaxIconDimension = 4096;

struct HandleCloser {
    void operator()(HANDLE handle) const noexcept { CloseHandle(handle); }
};
using UniqueHandle = std::unique_ptr<void, HandleCloser>;

// Device-level objects, independent of any window. Built on the prewarm thread or on demand, then moved into
// the window. Members are declared so that destruction (not move assignment) releases children before the device.
struct D3D12Core {
    bool is_warp{false};
    std::wstring adapter_name;
    ComPtr<IDXGIFactory4> dxgi_factory;
    ComPtr<IDXGIAdapter1> adapter;
    ComPtr<ID3D12Device> device;
    ComPtr<ID3D12Device> skia_device_proxy;
    ComPtr<ID3D12InfoQueue> info_queue; // non-null only while the debug layer is active
    ComPtr<ID3D12CommandQueue> command_queue;
    UniqueHandle fence_event;
    UniqueHandle device_removed_event; // manual-reset; signalled once the device is removed
    ComPtr<ID3D12Fence> fence;
    uint64_t fence_value{0};
    // Command objects solely for the PRESENT <-> RENDER_TARGET barriers around Skia
    ComPtr<ID3D12CommandAllocator> pre_allocators[kSwapChainBufferCount];
    ComPtr<ID3D12CommandAllocator> post_allocators[kSwapChainBufferCount];
    ComPtr<ID3D12GraphicsCommandList> barrier_cmd_list;
};

// Touched only on the UI thread, except that the prewarm thread writes `prewarmed` before it is joined.
struct DcompGlobalState {
    bool debug_layer{false};
    bool debug_layer_activated{false}; // process-wide and irreversible
    bool prefer_warp{false};
    bool com_initialized{false};
    uint32_t debug_error_count{0};
    ATOM window_class_atom{0};
    std::thread prewarm_thread;
    std::unique_ptr<D3D12Core> prewarmed;

    ~DcompGlobalState() {
        // Process exit without dcomp_global_shutdown: a joinable std::thread would terminate, and releasing
        // D3D12 objects under the loader lock is unsafe.
        if (prewarm_thread.joinable()) {
            prewarm_thread.detach();
        }
        (void)prewarmed.release();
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
    bool visible{true};
    bool attached{false};
    bool has_bounds{false};
    uint32_t content_width_px{0};
    uint32_t content_height_px{0};
    float bounds_x{0.0f};
    float bounds_y{0.0f};
    float bounds_w{0.0f};
    float bounds_h{0.0f};
    float clip_l{0.0f};
    float clip_t{0.0f};
    float clip_r{0.0f};
    float clip_b{0.0f};
    ComPtr<IDCompositionVisual2> visual;
};

struct DcompWindow {
    HWND hwnd{nullptr};
    std::atomic<bool> wake_pending{false};
    uint32_t width_px{1};
    uint32_t height_px{1};
    uint32_t swapchain_width_px{0};
    uint32_t swapchain_height_px{0};
    float dpi_scale{1.0f};
    bool resizable{true};
    bool decorated{true};
    bool mouse_inside{false};
    int32_t cursor_id{DCOMP_CURSOR_ARROW};
    uint32_t min_width_px{0};
    uint32_t min_height_px{0};
    uint32_t max_width_px{0};
    uint32_t max_height_px{0};
    wchar_t high_surrogate{0};
    uint32_t active_mouse_buttons{0};
    WPARAM consumed_shell_key{0}; // held media/browser key whose key-down the application consumed

    // Pre-TranslateMessage key-down character capture (preserves composed dead-key parity on WM_KEYDOWN)
    bool has_pre_translated_keydown{false};
    WPARAM pre_translated_keydown_vk{0};
    uint32_t pre_translated_keydown_cp{0};

    // Placement (see apply_placement)
    bool fullscreen{false};
    DWORD windowed_style{0};                      // style to return to while fullscreen
    RECT windowed_rect{};                         // rcNormalPosition to return to while fullscreen
    int32_t hidden_mode{DCOMP_PLACEMENT_NORMAL};  // mode the next show uses; meaningful only while hidden
    POINT default_origin{};                       // workspace origin for placements saved on a missing monitor
    bool host_placing{false};                     // inside a host-initiated move whose size is already final

    HICON icon_big{nullptr};
    HICON icon_small{nullptr};

    // Callbacks
    DcompEventCallback on_event{nullptr};
    void* user_data{nullptr};
    DcompImeCallback on_ime{nullptr};
    void* ime_user_data{nullptr};
    bool ime_enabled{false};
    bool ime_composing{false};
    bool ime_suppress_callbacks{false};
    uint64_t ime_session_id{0};
    RECT ime_cursor_rect{0, 0, 1, 20};
    bool has_ime_cursor_rect{false};

    // DXGI / D3D12
    D3D12Core core;
    ComPtr<IDXGISwapChain3> swap_chain;
    HANDLE frame_latency_waitable{nullptr};
    ComPtr<ID3D12Resource> backbuffers[kSwapChainBufferCount];
    uint64_t backbuffer_fence_values[kSwapChainBufferCount]{};
    // Set once presented: the GPU state is PRESENT while Skia still tracks RENDER_TARGET, so the next
    // prepare must restore RENDER_TARGET.
    bool backbuffer_needs_rt_barrier[kSwapChainBufferCount]{};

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

// Internal graphics helpers (dcomp_graphics.cpp / dcomp_skia_device_proxy.cpp)
ID3D12Device* dcomp_create_skia_device_proxy(ID3D12Device* real_device);
DcompResult dcomp_graphics_init(DcompWindow* win, bool prefer_warp);
void dcomp_graphics_destroy(DcompWindow* win);

// Internal plane helpers (dcomp_planes.cpp)
void dcomp_planes_detach_all(DcompWindow* win);
void dcomp_planes_orphan_all(DcompWindow* win);
DcompResult dcomp_planes_rebuild_visual_tree(DcompWindow* win);
