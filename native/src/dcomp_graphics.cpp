#include "dcomp_host_internal.h"

#include <algorithm>
#include <cstdio>
#include <cstring>

// Compile-time C ABI verification (x64 & arm64 parity)
static_assert(sizeof(wchar_t) == 2, "Windows wchar_t must be 16-bit UTF-16");
static_assert(sizeof(DcompResult) == 4, "DcompResult enum must be 32-bit");
static_assert(sizeof(DcompEvent) == 64, "DcompEvent must be 64 bytes");
static_assert(alignof(DcompEvent) == 8, "DcompEvent must be 8-byte aligned");
static_assert(offsetof(DcompEvent, type) == 0);
static_assert(offsetof(DcompEvent, modifiers) == 4);
static_assert(offsetof(DcompEvent, buttons_mask) == 8);
static_assert(offsetof(DcompEvent, i0) == 12);
static_assert(offsetof(DcompEvent, i1) == 16);
static_assert(offsetof(DcompEvent, i2) == 20);
static_assert(offsetof(DcompEvent, i3) == 24);
static_assert(offsetof(DcompEvent, flags) == 28);
static_assert(offsetof(DcompEvent, f0) == 32);
static_assert(offsetof(DcompEvent, f1) == 36);
static_assert(offsetof(DcompEvent, f2) == 40);
static_assert(offsetof(DcompEvent, f3) == 44);
static_assert(offsetof(DcompEvent, timestamp_ms) == 48);
static_assert(offsetof(DcompEvent, reserved) == 56);

static_assert(sizeof(DcompWindowConfig) == 64, "DcompWindowConfig must be 64 bytes on 64-bit Windows");
static_assert(offsetof(DcompWindowConfig, title_utf16) == 48);
static_assert(offsetof(DcompWindowConfig, initial_placement) == 56);

static_assert(sizeof(DcompD3D12Handles) == 56, "DcompD3D12Handles must be 56 bytes");
static_assert(offsetof(DcompD3D12Handles, dpi_scale) == 24);
static_assert(offsetof(DcompD3D12Handles, adapter_ptr) == 32);
static_assert(offsetof(DcompD3D12Handles, device_ptr) == 40);
static_assert(offsetof(DcompD3D12Handles, command_queue_ptr) == 48);

static_assert(sizeof(DcompGLHandles) == 88, "DcompGLHandles must be 88 bytes");
static_assert(offsetof(DcompGLHandles, dpi_scale) == 12);
static_assert(offsetof(DcompGLHandles, wl_display_ptr) == 40);
static_assert(offsetof(DcompGLHandles, get_proc_fn_ptr) == 80);

static_assert(sizeof(DcompWindowPlacement) == 24, "DcompWindowPlacement must be 24 bytes");
static_assert(offsetof(DcompWindowPlacement, mode) == 20);

DcompGlobalState g_state;
thread_local uint32_t tl_com_refcount = 0;

bool dcomp_is_device_lost_hr(HRESULT hr) {
    return hr == DXGI_ERROR_DEVICE_REMOVED ||
           hr == DXGI_ERROR_DEVICE_RESET ||
           hr == DXGI_ERROR_DEVICE_HUNG ||
           hr == DXGI_ERROR_DRIVER_INTERNAL_ERROR;
}

static void log_hr(const char* label, HRESULT hr) {
    std::fprintf(stderr, "[dcomp_host] %s failed: HRESULT=0x%08lX\n", label, static_cast<unsigned long>(hr));
    std::fflush(stderr);
}

static bool try_enable_process_debug_layer() {
    if (g_state.debug_layer_activated.load(std::memory_order_acquire)) {
        return true;
    }
    ComPtr<ID3D12Debug> debug_controller;
    if (SUCCEEDED(D3D12GetDebugInterface(IID_PPV_ARGS(&debug_controller)))) {
        debug_controller->EnableDebugLayer();
        ComPtr<ID3D12Debug1> debug1;
        if (SUCCEEDED(debug_controller.As(&debug1))) {
            debug1->SetEnableSynchronizedCommandQueueValidation(TRUE);
        }
        g_state.debug_layer_activated.store(true, std::memory_order_release);
        return true;
    }
    return false;
}

uint32_t dcomp_graphics_drain_info_queue(DcompWindow* win) {
    if (!win || !win->info_queue) {
        return 0;
    }
    uint32_t new_errors = 0;
    const UINT64 count = win->info_queue->GetNumStoredMessagesAllowedByRetrievalFilter();
    for (UINT64 i = 0; i < count; ++i) {
        SIZE_T msg_len = 0;
        if (FAILED(win->info_queue->GetMessage(i, nullptr, &msg_len)) || msg_len == 0) {
            continue;
        }
        std::vector<uint8_t> buf(msg_len);
        auto* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
        if (SUCCEEDED(win->info_queue->GetMessage(i, msg, &msg_len))) {
            if (msg->Severity == D3D12_MESSAGE_SEVERITY_CORRUPTION ||
                msg->Severity == D3D12_MESSAGE_SEVERITY_ERROR) {
                ++new_errors;
                g_state.debug_error_count.fetch_add(1, std::memory_order_relaxed);
                std::fprintf(stderr, "[dcomp_host][D3D12 ERROR][id=%d] %s\n",
                             static_cast<int>(msg->ID),
                             msg->pDescription ? msg->pDescription : "(null)");
                std::fflush(stderr);
            } else if (msg->Severity == D3D12_MESSAGE_SEVERITY_WARNING) {
                std::fprintf(stderr, "[dcomp_host][D3D12 WARN][id=%d] %s\n",
                             static_cast<int>(msg->ID),
                             msg->pDescription ? msg->pDescription : "(null)");
                std::fflush(stderr);
            }
        }
    }
    win->info_queue->ClearStoredMessages();
    return new_errors;
}

DcompResult dcomp_graphics_acquire_backbuffers(DcompWindow* win) {
    if (!win || !win->swap_chain) {
        return DCOMP_ERR_INVALID_ARG;
    }
    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        HRESULT hr = win->swap_chain->GetBuffer(i, IID_PPV_ARGS(&win->backbuffers[i]));
        if (FAILED(hr)) {
            log_hr("IDXGISwapChain3::GetBuffer", hr);
            dcomp_graphics_release_backbuffers(win);
            return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DXGI;
        }
        win->backbuffer_fence_values[i] = 0;
        win->backbuffer_states[i] = BackbufferState::FreshCommon;
    }
    return DCOMP_OK;
}

void dcomp_graphics_release_backbuffers(DcompWindow* win) {
    if (!win) return;
    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        win->backbuffers[i].Reset();
        win->backbuffer_fence_values[i] = 0;
        win->backbuffer_states[i] = BackbufferState::FreshCommon;
    }
}

static DcompResult create_device_for_adapter(
    IDXGIAdapter1* adapter,
    ComPtr<ID3D12Device>& out_device
) {
    HRESULT hr = D3D12CreateDevice(adapter, D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&out_device));
    if (FAILED(hr)) {
        return DCOMP_ERR_D3D12;
    }
    return DCOMP_OK;
}

static DcompResult create_d3d12_core(
    bool use_debug,
    bool want_warp,
    DcompPrewarmedD3D12& out
) {
    out.reset();
    out.debug_layer = use_debug;
    out.prefer_warp = want_warp;
    out.is_warp = false;
    out.debug_layer_active = false;
    out.result = DCOMP_ERR_D3D12;

    if (use_debug) {
        if (!try_enable_process_debug_layer()) {
            std::fprintf(stderr, "[dcomp_host] D3D12 Debug Layer requested but d3d12SDKLayers.dll unavailable\n");
            std::fflush(stderr);
        }
    }

    const UINT factory_flags = (use_debug && g_state.debug_layer_activated.load(std::memory_order_acquire))
        ? DXGI_CREATE_FACTORY_DEBUG
        : 0;
    HRESULT hr = CreateDXGIFactory2(factory_flags, IID_PPV_ARGS(&out.dxgi_factory));
    if (FAILED(hr) && factory_flags != 0) {
        hr = CreateDXGIFactory2(0, IID_PPV_ARGS(&out.dxgi_factory));
    }
    if (FAILED(hr)) {
        log_hr("CreateDXGIFactory2", hr);
        out.result = DCOMP_ERR_DXGI;
        return out.result;
    }

    if (!want_warp) {
        for (UINT idx = 0;; ++idx) {
            ComPtr<IDXGIAdapter1> candidate;
            HRESULT enum_hr = out.dxgi_factory->EnumAdapterByGpuPreference(
                idx, DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE, IID_PPV_ARGS(&candidate)
            );
            if (enum_hr == DXGI_ERROR_NOT_FOUND || FAILED(enum_hr)) {
                break;
            }
            DXGI_ADAPTER_DESC1 desc{};
            if (FAILED(candidate->GetDesc1(&desc))) {
                continue;
            }
            if ((desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) != 0) {
                continue;
            }
            ComPtr<ID3D12Device> dev;
            if (create_device_for_adapter(candidate.Get(), dev) == DCOMP_OK) {
                out.adapter = candidate;
                out.device = dev;
                out.adapter_name = desc.Description;
                out.is_warp = false;
                break;
            }
        }
    }

    if (!out.device) {
        ComPtr<IDXGIAdapter1> warp_adapter;
        hr = out.dxgi_factory->EnumWarpAdapter(IID_PPV_ARGS(&warp_adapter));
        if (FAILED(hr)) {
            log_hr("EnumWarpAdapter", hr);
            out.reset();
            out.result = DCOMP_ERR_DXGI;
            return out.result;
        }
        ComPtr<ID3D12Device> dev;
        if (create_device_for_adapter(warp_adapter.Get(), dev) != DCOMP_OK) {
            std::fprintf(stderr, "[dcomp_host] Failed to create WARP D3D12 device\n");
            out.reset();
            out.result = DCOMP_ERR_D3D12;
            return out.result;
        }
        DXGI_ADAPTER_DESC1 desc{};
        warp_adapter->GetDesc1(&desc);
        out.adapter = warp_adapter;
        out.device = dev;
        out.adapter_name = desc.Description;
        out.is_warp = true;
    }

    if (use_debug && g_state.debug_layer_activated.load(std::memory_order_acquire)) {
        if (SUCCEEDED(out.device.As(&out.info_queue))) {
            out.info_queue->ClearStoredMessages();
            out.debug_layer_active = true;
        }
    }

    out.skia_device_proxy.Attach(dcomp_create_skia_device_proxy(out.device.Get()));
    if (!out.skia_device_proxy) {
        out.reset();
        out.result = DCOMP_ERR_OUT_OF_MEMORY;
        return out.result;
    }

    D3D12_COMMAND_QUEUE_DESC qdesc{};
    qdesc.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    qdesc.Priority = D3D12_COMMAND_QUEUE_PRIORITY_NORMAL;
    qdesc.Flags = D3D12_COMMAND_QUEUE_FLAG_NONE;
    qdesc.NodeMask = 0;
    hr = out.device->CreateCommandQueue(&qdesc, IID_PPV_ARGS(&out.command_queue));
    if (FAILED(hr)) {
        log_hr("CreateCommandQueue", hr);
        out.reset();
        out.result = DCOMP_ERR_D3D12;
        return out.result;
    }

    hr = out.device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&out.fence));
    if (FAILED(hr)) {
        log_hr("CreateFence", hr);
        out.reset();
        out.result = DCOMP_ERR_D3D12;
        return out.result;
    }
    out.fence_event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!out.fence_event) {
        out.reset();
        out.result = DCOMP_ERR_WIN32;
        return out.result;
    }

    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        if (FAILED(out.device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&out.pre_allocators[i]))) ||
            FAILED(out.device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&out.post_allocators[i])))) {
            out.reset();
            out.result = DCOMP_ERR_D3D12;
            return out.result;
        }
    }
    hr = out.device->CreateCommandList(
        0, D3D12_COMMAND_LIST_TYPE_DIRECT, out.pre_allocators[0].Get(), nullptr, IID_PPV_ARGS(&out.barrier_cmd_list)
    );
    if (FAILED(hr)) {
        log_hr("CreateCommandList(barrier)", hr);
        out.reset();
        out.result = DCOMP_ERR_D3D12;
        return out.result;
    }
    out.barrier_cmd_list->Close();

    out.result = DCOMP_OK;
    return DCOMP_OK;
}

static std::unique_ptr<DcompPrewarmedD3D12> claim_prewarmed_d3d12() {
    std::thread to_join;
    {
        std::lock_guard<std::mutex> lock(g_state.prewarm_mutex);
        if (g_state.prewarm_thread.joinable()) {
            to_join = std::move(g_state.prewarm_thread);
        }
    }
    if (to_join.joinable()) {
        to_join.join();
    }
    std::lock_guard<std::mutex> lock(g_state.prewarm_mutex);
    return std::move(g_state.prewarmed);
}

static void discard_prewarmed_d3d12() {
    auto stale = claim_prewarmed_d3d12();
    if (stale) {
        stale->reset();
    }
}

DcompResult dcomp_graphics_init(DcompWindow* win) {
    if (!win || !win->hwnd) {
        return DCOMP_ERR_INVALID_ARG;
    }

    const bool use_debug = win->debug_layer || g_state.debug_layer_enabled.load(std::memory_order_relaxed);
    // Controlled solely by win->prefer_warp (initialized from cfg || g_state at window create time)
    // so dcomp_window_recreate_graphics(win, 0) can always switch back to hardware.
    const bool want_warp = win->prefer_warp;
    win->debug_layer_active = false;

    std::unique_ptr<DcompPrewarmedD3D12> core = claim_prewarmed_d3d12();
    if (!core || core->result != DCOMP_OK || core->debug_layer != use_debug || core->prefer_warp != want_warp) {
        core = std::make_unique<DcompPrewarmedD3D12>();
        DcompResult core_res = create_d3d12_core(use_debug, want_warp, *core);
        if (core_res != DCOMP_OK) {
            dcomp_graphics_destroy(win);
            return core_res;
        }
    }

    // Transfer ownership of the D3D12 core objects directly into the window (0 extra COM refs)
    win->dxgi_factory = std::move(core->dxgi_factory);
    win->adapter = std::move(core->adapter);
    win->adapter_name = std::move(core->adapter_name);
    win->device = std::move(core->device);
    win->skia_device_proxy = std::move(core->skia_device_proxy);
    win->info_queue = std::move(core->info_queue);
    win->command_queue = std::move(core->command_queue);
    win->fence = std::move(core->fence);
    win->fence_value = 0;
    win->fence_event = core->fence_event;
    core->fence_event = nullptr;
    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        win->pre_allocators[i] = std::move(core->pre_allocators[i]);
        win->post_allocators[i] = std::move(core->post_allocators[i]);
        win->backbuffer_states[i] = BackbufferState::FreshCommon;
    }
    win->barrier_cmd_list = std::move(core->barrier_cmd_list);
    win->is_warp = core->is_warp;
    win->debug_layer_active = core->debug_layer_active;
    core.reset();

    HRESULT hr = S_OK;

    // Create flip-model premultiplied-alpha waitable composition swapchain
    DXGI_SWAP_CHAIN_DESC1 sc_desc{};
    sc_desc.Width = std::max<uint32_t>(1u, win->width_px);
    sc_desc.Height = std::max<uint32_t>(1u, win->height_px);
    sc_desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    sc_desc.Stereo = FALSE;
    sc_desc.SampleDesc.Count = 1;
    sc_desc.SampleDesc.Quality = 0;
    sc_desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sc_desc.BufferCount = kSwapChainBufferCount;
    sc_desc.Scaling = DXGI_SCALING_STRETCH;
    sc_desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    sc_desc.AlphaMode = DXGI_ALPHA_MODE_PREMULTIPLIED;
    sc_desc.Flags = DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT;

    ComPtr<IDXGISwapChain1> sc1;
    hr = win->dxgi_factory->CreateSwapChainForComposition(
        win->command_queue.Get(),
        &sc_desc,
        nullptr,
        &sc1
    );
    if (FAILED(hr)) {
        log_hr("CreateSwapChainForComposition", hr);
        dcomp_graphics_destroy(win);
        return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DXGI;
    }

    hr = sc1.As(&win->swap_chain);
    if (FAILED(hr)) {
        log_hr("QueryInterface(IDXGISwapChain3)", hr);
        dcomp_graphics_destroy(win);
        return DCOMP_ERR_DXGI;
    }
    win->swapchain_width_px = sc_desc.Width;
    win->swapchain_height_px = sc_desc.Height;

    hr = win->swap_chain->SetMaximumFrameLatency(kMaxFrameLatency);
    if (FAILED(hr)) {
        log_hr("SetMaximumFrameLatency", hr);
    }
    win->frame_latency_waitable = win->swap_chain->GetFrameLatencyWaitableObject();

    DcompResult acq = dcomp_graphics_acquire_backbuffers(win);
    if (acq != DCOMP_OK) {
        dcomp_graphics_destroy(win);
        return acq;
    }

    // Create DirectComposition device, target, and 3-layer visual tree
    hr = DCompositionCreateDevice2(nullptr, IID_PPV_ARGS(&win->dcomp_device));
    if (FAILED(hr)) {
        log_hr("DCompositionCreateDevice2", hr);
        dcomp_graphics_destroy(win);
        return DCOMP_ERR_DCOMP;
    }

    hr = win->dcomp_device->CreateTargetForHwnd(win->hwnd, TRUE, &win->dcomp_target);
    if (FAILED(hr)) {
        log_hr("CreateTargetForHwnd", hr);
        dcomp_graphics_destroy(win);
        return DCOMP_ERR_DCOMP;
    }

    if (FAILED(win->dcomp_device->CreateVisual(&win->root_visual)) ||
        FAILED(win->dcomp_device->CreateVisual(&win->underlay_root_visual)) ||
        FAILED(win->dcomp_device->CreateVisual(&win->compose_visual)) ||
        FAILED(win->dcomp_device->CreateVisual(&win->overlay_root_visual))) {
        std::fprintf(stderr, "[dcomp_host] Failed to create DirectComposition visuals\n");
        dcomp_graphics_destroy(win);
        return DCOMP_ERR_DCOMP;
    }

    hr = win->compose_visual->SetContent(win->swap_chain.Get());
    if (FAILED(hr)) {
        log_hr("compose_visual->SetContent", hr);
        dcomp_graphics_destroy(win);
        return DCOMP_ERR_DCOMP;
    }

    if (FAILED(win->root_visual->AddVisual(win->underlay_root_visual.Get(), FALSE, nullptr)) ||
        FAILED(win->root_visual->AddVisual(win->compose_visual.Get(), TRUE, win->underlay_root_visual.Get())) ||
        FAILED(win->root_visual->AddVisual(win->overlay_root_visual.Get(), TRUE, win->compose_visual.Get())) ||
        FAILED(win->dcomp_target->SetRoot(win->root_visual.Get()))) {
        std::fprintf(stderr, "[dcomp_host] Failed to assemble DirectComposition visual tree\n");
        dcomp_graphics_destroy(win);
        return DCOMP_ERR_DCOMP;
    }

    // Re-attach any surviving plane visual slots (device-dependent contents were cleared on detach)
    DcompResult rebuild_res = dcomp_planes_rebuild_visual_tree(win);
    if (rebuild_res != DCOMP_OK) {
        dcomp_graphics_destroy(win);
        return rebuild_res;
    }

    hr = win->dcomp_device->Commit();
    if (FAILED(hr)) {
        log_hr("dcomp_device->Commit (init)", hr);
        dcomp_graphics_destroy(win);
        return DCOMP_ERR_DCOMP;
    }

    dcomp_graphics_drain_info_queue(win);
    return DCOMP_OK;
}

void dcomp_graphics_destroy(DcompWindow* win) {
    if (!win) return;

    // 1. Drain GPU before releasing any D3D12/DXGI resources
    if (win->command_queue && win->fence && win->fence_event) {
        dcomp_window_drain_gpu(win);
    }

    // 2. Drain any remaining debug messages before tearing down info_queue
    dcomp_graphics_drain_info_queue(win);

    // 3. Tear down DirectComposition visual tree & clear cross-device plane contents so dead devices aren't pinned
    dcomp_planes_detach_all(win, /*clear_cross_device_content=*/true);
    if (win->compose_visual) {
        win->compose_visual->SetContent(nullptr);
    }
    if (win->root_visual) {
        win->root_visual->RemoveAllVisuals();
    }
    if (win->dcomp_target) {
        win->dcomp_target->SetRoot(nullptr);
    }
    if (win->dcomp_device) {
        win->dcomp_device->Commit();
        win->dcomp_device->WaitForCommitCompletion();
    }

    win->overlay_root_visual.Reset();
    win->compose_visual.Reset();
    win->underlay_root_visual.Reset();
    win->root_visual.Reset();
    win->dcomp_target.Reset();
    win->dcomp_device.Reset();

    // 4. Close waitable swapchain handle and release backbuffers + swapchain + barrier command objects
    if (win->frame_latency_waitable) {
        CloseHandle(win->frame_latency_waitable);
        win->frame_latency_waitable = nullptr;
    }
    win->barrier_cmd_list.Reset();
    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        win->pre_allocators[i].Reset();
        win->post_allocators[i].Reset();
    }
    dcomp_graphics_release_backbuffers(win);
    win->swap_chain.Reset();
    win->swapchain_width_px = 0;
    win->swapchain_height_px = 0;

    // 5. Release fence and command queue
    win->fence.Reset();
    if (win->fence_event) {
        CloseHandle(win->fence_event);
        win->fence_event = nullptr;
    }
    win->command_queue.Reset();

    // 6. Release Skia device proxy & optional per-device ReportLiveDeviceObjects before releasing device
    win->skia_device_proxy.Reset();
    const bool use_debug = win->debug_layer_active;
    win->debug_layer_active = false;
    win->info_queue.Reset();
    if (use_debug && win->device) {
        ComPtr<ID3D12DebugDevice> debug_device;
        if (SUCCEEDED(win->device.As(&debug_device))) {
            debug_device->ReportLiveDeviceObjects(
                static_cast<D3D12_RLDO_FLAGS>(D3D12_RLDO_DETAIL | D3D12_RLDO_IGNORE_INTERNAL)
            );
        }
    }

    // 7. Release device, adapter, factory
    win->device.Reset();
    win->adapter.Reset();
    win->dxgi_factory.Reset();
    win->adapter_name.clear();
}

static DcompResult wait_fence_value(ID3D12Fence* fence, HANDLE event_handle, uint64_t target) {
    if (!fence || !event_handle) return DCOMP_ERR_INVALID_ARG;
    const uint64_t completed = fence->GetCompletedValue();
    if (completed == UINT64_MAX) {
        return DCOMP_ERR_DEVICE_LOST;
    }
    if (completed < target) {
        HRESULT hr = fence->SetEventOnCompletion(target, event_handle);
        if (FAILED(hr)) {
            return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;
        }
        const DWORD wait_res = WaitForSingleObject(event_handle, INFINITE);
        if (wait_res != WAIT_OBJECT_0) {
            return DCOMP_ERR_WIN32;
        }
        if (fence->GetCompletedValue() == UINT64_MAX) {
            return DCOMP_ERR_DEVICE_LOST;
        }
    }
    return DCOMP_OK;
}

static DcompResult submit_backbuffer_barrier(
    DcompWindow* win,
    ID3D12CommandAllocator* alloc,
    uint32_t index,
    D3D12_RESOURCE_STATES before,
    D3D12_RESOURCE_STATES after
) {
    if (!win || !alloc || !win->barrier_cmd_list || index >= kSwapChainBufferCount || !win->backbuffers[index]) {
        return DCOMP_ERR_INVALID_ARG;
    }
    HRESULT hr = alloc->Reset();
    if (FAILED(hr)) return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;
    hr = win->barrier_cmd_list->Reset(alloc, nullptr);
    if (FAILED(hr)) return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;

    D3D12_RESOURCE_BARRIER barrier{};
    barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    barrier.Transition.pResource = win->backbuffers[index].Get();
    barrier.Transition.StateBefore = before;
    barrier.Transition.StateAfter = after;
    barrier.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    win->barrier_cmd_list->ResourceBarrier(1, &barrier);

    hr = win->barrier_cmd_list->Close();
    if (FAILED(hr)) return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;

    ID3D12CommandList* lists[] = { win->barrier_cmd_list.Get() };
    win->command_queue->ExecuteCommandLists(1, lists);
    return DCOMP_OK;
}

static DcompResult signal_backbuffer_fence(DcompWindow* win, uint32_t idx) {
    const uint64_t signal_val = ++win->fence_value;
    HRESULT hr = win->command_queue->Signal(win->fence.Get(), signal_val);
    if (FAILED(hr)) {
        log_hr("ID3D12CommandQueue::Signal", hr);
        return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;
    }
    win->backbuffer_fence_values[idx] = signal_val;
    return DCOMP_OK;
}

extern "C" {

DCOMP_API uint32_t dcomp_get_abi_version(void) {
    return DCOMP_HOST_ABI_VERSION;
}

DCOMP_API DcompResult dcomp_global_init(uint32_t abi_version, uint32_t flags) {
    if (abi_version != DCOMP_HOST_ABI_VERSION) {
        return DCOMP_ERR_ABI_MISMATCH;
    }

    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);

    // Per-thread STA COM initialization (safe across multiple threads/windows)
    if (tl_com_refcount == 0) {
        HRESULT hr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE);
        if (SUCCEEDED(hr)) {
            tl_com_refcount = 1;
        }
    } else {
        ++tl_com_refcount;
    }

    std::lock_guard<std::mutex> lock(g_state.mutex);
    const bool want_debug = (flags & DCOMP_INIT_FLAG_DEBUG_LAYER) != 0;
    const bool want_warp = (flags & DCOMP_INIT_FLAG_PREFER_WARP) != 0;
    if (g_state.init_refcount == 0) {
        g_state.debug_layer_enabled.store(want_debug, std::memory_order_relaxed);
        g_state.prefer_warp.store(want_warp, std::memory_order_relaxed);
        if (want_debug) {
            try_enable_process_debug_layer();
        }
    } else {
        if (want_debug) {
            g_state.debug_layer_enabled.store(true, std::memory_order_relaxed);
            try_enable_process_debug_layer();
        }
        g_state.prefer_warp.store(want_warp, std::memory_order_relaxed);
    }
    ++g_state.init_refcount;
    g_state.initialized.store(true, std::memory_order_release);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_prewarm_d3d12_async(uint32_t flags) {
    std::lock_guard<std::mutex> op_lock(g_state.prewarm_op_mutex);
    discard_prewarmed_d3d12();

    const bool use_debug = ((flags & DCOMP_INIT_FLAG_DEBUG_LAYER) != 0) ||
                           g_state.debug_layer_enabled.load(std::memory_order_relaxed);
    const bool want_warp = ((flags & DCOMP_INIT_FLAG_PREFER_WARP) != 0) ||
                           g_state.prefer_warp.load(std::memory_order_relaxed);

    std::lock_guard<std::mutex> lock(g_state.prewarm_mutex);
    g_state.prewarm_thread = std::thread([use_debug, want_warp]() {
        const HRESULT com_hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        auto bundle = std::make_unique<DcompPrewarmedD3D12>();
        create_d3d12_core(use_debug, want_warp, *bundle);
        {
            std::lock_guard<std::mutex> inner(g_state.prewarm_mutex);
            g_state.prewarmed = std::move(bundle);
        }
        if (SUCCEEDED(com_hr)) {
            CoUninitialize();
        }
    });
    return DCOMP_OK;
}

DCOMP_API void dcomp_global_shutdown(void) {
    discard_prewarmed_d3d12();

    if (tl_com_refcount > 0) {
        --tl_com_refcount;
        if (tl_com_refcount == 0) {
            CoUninitialize();
        }
    }

    std::lock_guard<std::mutex> lock(g_state.mutex);
    if (g_state.init_refcount > 0) {
        --g_state.init_refcount;
    }
    if (g_state.init_refcount == 0) {
        g_state.initialized.store(false, std::memory_order_release);
        g_state.prefer_warp.store(false, std::memory_order_relaxed);
    }
}

DCOMP_API uint32_t dcomp_get_debug_error_count(void) {
    return g_state.debug_error_count.load(std::memory_order_relaxed);
}

DCOMP_API void dcomp_reset_debug_error_count(void) {
    g_state.debug_error_count.store(0, std::memory_order_relaxed);
}

DCOMP_API int32_t dcomp_is_dxgi_debug_available(void) {
    ComPtr<IDXGIDebug1> dxgi_debug;
    return SUCCEEDED(DXGIGetDebugInterface1(0, IID_PPV_ARGS(&dxgi_debug))) ? 1 : 0;
}

DCOMP_API int32_t dcomp_window_is_debug_layer_active(DcompWindow* win) {
    if (!win) return 0;
    return win->debug_layer_active ? 1 : 0;
}

DCOMP_API DcompResult dcomp_report_live_objects(uint32_t* out_live_count) {
    discard_prewarmed_d3d12();
    if (out_live_count) {
        *out_live_count = 0;
    }

    ComPtr<IDXGIDebug1> dxgi_debug;
    if (FAILED(DXGIGetDebugInterface1(0, IID_PPV_ARGS(&dxgi_debug)))) {
        return DCOMP_OK;
    }
    // A destroyed synthetic underlay releases its objects on its own thread once its queue ran; one still waiting
    // after this is reported.
    dcomp_synth_underlays_wait_released(2000);

    ComPtr<IDXGIInfoQueue> dxgi_info_queue;
    const bool has_queue = SUCCEEDED(DXGIGetDebugInterface1(0, IID_PPV_ARGS(&dxgi_info_queue)));
    if (has_queue) {
        dxgi_info_queue->ClearStoredMessages(DXGI_DEBUG_ALL);
    }

    dxgi_debug->ReportLiveObjects(
        DXGI_DEBUG_ALL,
        static_cast<DXGI_DEBUG_RLO_FLAGS>(DXGI_DEBUG_RLO_DETAIL | DXGI_DEBUG_RLO_IGNORE_INTERNAL)
    );

    uint32_t live_count = 0;
    if (has_queue) {
        const UINT64 count = dxgi_info_queue->GetNumStoredMessages(DXGI_DEBUG_ALL);
        for (UINT64 i = 0; i < count; ++i) {
            SIZE_T len = 0;
            if (FAILED(dxgi_info_queue->GetMessage(DXGI_DEBUG_ALL, i, nullptr, &len)) || len == 0) {
                continue;
            }
            std::vector<uint8_t> buf(len);
            auto* msg = reinterpret_cast<DXGI_INFO_QUEUE_MESSAGE*>(buf.data());
            if (SUCCEEDED(dxgi_info_queue->GetMessage(DXGI_DEBUG_ALL, i, msg, &len))) {
                if (msg->Severity <= DXGI_INFO_QUEUE_MESSAGE_SEVERITY_WARNING) {
                    ++live_count;
                    std::fprintf(stderr, "[dcomp_host][LIVE OBJECT][sev=%d] %s\n",
                                 static_cast<int>(msg->Severity),
                                 msg->pDescription ? msg->pDescription : "(null)");
                    std::fflush(stderr);
                }
            }
        }
        dxgi_info_queue->ClearStoredMessages(DXGI_DEBUG_ALL);
    }

    if (out_live_count) {
        *out_live_count = live_count;
    }
    return DCOMP_OK;
}

DCOMP_API uint32_t dcomp_window_get_backend_type(DcompWindow* win) {
    (void)win;
    return DCOMP_BACKEND_D3D12;
}

DCOMP_API DcompResult dcomp_window_get_gl_handles(DcompWindow* win, DcompGLHandles* out_handles) {
    (void)win;
    (void)out_handles;
    return DCOMP_ERR_INVALID_ARG;
}

DCOMP_API DcompResult dcomp_window_get_d3d12_handles(DcompWindow* win, DcompD3D12Handles* out_handles) {
    if (!win || !out_handles || out_handles->struct_size < sizeof(DcompD3D12Handles)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (!win->adapter || !win->device || !win->command_queue) {
        return DCOMP_ERR_D3D12;
    }
    out_handles->buffer_count = kSwapChainBufferCount;
    out_handles->dxgi_format = static_cast<uint32_t>(DXGI_FORMAT_B8G8R8A8_UNORM);
    out_handles->is_warp = win->is_warp ? 1u : 0u;
    out_handles->width_px = (win->swapchain_width_px > 0) ? win->swapchain_width_px : win->width_px;
    out_handles->height_px = (win->swapchain_height_px > 0) ? win->swapchain_height_px : win->height_px;
    out_handles->dpi_scale = win->dpi_scale;
    out_handles->reserved = 0;
    out_handles->adapter_ptr = ptr_to_u64(win->adapter.Get());
    out_handles->device_ptr = ptr_to_u64(win->device.Get());
    out_handles->command_queue_ptr = ptr_to_u64(win->command_queue.Get());
    return DCOMP_OK;
}

DCOMP_API uint64_t dcomp_window_get_skia_device(DcompWindow* win) {
    if (!win) return 0;
    if (win->skia_device_proxy) {
        return ptr_to_u64(win->skia_device_proxy.Get());
    }
    return ptr_to_u64(win->device.Get());
}

DCOMP_API DcompResult dcomp_window_get_backbuffer(DcompWindow* win, uint32_t index, uint64_t* out_resource_ptr) {
    if (!win || !out_resource_ptr || index >= kSwapChainBufferCount || !win->backbuffers[index]) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_resource_ptr = ptr_to_u64(win->backbuffers[index].Get());
    return DCOMP_OK;
}

DCOMP_API uint32_t dcomp_window_get_current_backbuffer_index(DcompWindow* win) {
    if (!win || !win->swap_chain) return 0;
    return win->swap_chain->GetCurrentBackBufferIndex();
}

DCOMP_API DcompResult dcomp_window_wait_for_backbuffer(DcompWindow* win, uint32_t index) {
    if (!win || index >= kSwapChainBufferCount || !win->fence || !win->fence_event) {
        return DCOMP_ERR_INVALID_ARG;
    }
    const uint64_t target = win->backbuffer_fence_values[index];
    if (target == 0) {
        return (win->fence->GetCompletedValue() == UINT64_MAX) ? DCOMP_ERR_DEVICE_LOST : DCOMP_OK;
    }
    return wait_fence_value(win->fence.Get(), win->fence_event, target);
}

DCOMP_API DcompResult dcomp_window_prepare_backbuffer(DcompWindow* win, uint32_t index) {
    if (!win || index >= kSwapChainBufferCount) return DCOMP_ERR_INVALID_ARG;
    DcompResult wait_res = dcomp_window_wait_for_backbuffer(win, index);
    if (wait_res != DCOMP_OK) {
        return wait_res;
    }
    // 3-state machine prevents duplicate PRESENT->RT transitions or allocator reuse races if a frame aborts
    // between prepare_backbuffer and present_and_commit.
    if (win->backbuffer_states[index] == BackbufferState::PresentedSkiaCachedRT) {
        DcompResult bar_res = submit_backbuffer_barrier(
            win,
            win->pre_allocators[index].Get(),
            index,
            D3D12_RESOURCE_STATE_PRESENT,
            D3D12_RESOURCE_STATE_RENDER_TARGET
        );
        if (bar_res != DCOMP_OK) {
            return bar_res;
        }
        win->backbuffer_states[index] = BackbufferState::PreparedRT;
        // Track pre_allocators[index] execution on fence immediately so a skipped present cannot race reset
        DcompResult sig_res = signal_backbuffer_fence(win, index);
        if (sig_res != DCOMP_OK) {
            return sig_res;
        }
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_drain_gpu(DcompWindow* win) {
    if (!win || !win->command_queue || !win->fence || !win->fence_event) {
        return DCOMP_OK;
    }
    if (win->fence->GetCompletedValue() == UINT64_MAX) {
        return DCOMP_ERR_DEVICE_LOST;
    }
    const uint64_t target = ++win->fence_value;
    HRESULT hr = win->command_queue->Signal(win->fence.Get(), target);
    if (FAILED(hr)) {
        return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;
    }
    return wait_fence_value(win->fence.Get(), win->fence_event, target);
}

DCOMP_API DcompResult dcomp_window_resize_swapchain(DcompWindow* win, uint32_t width_px, uint32_t height_px) {
    if (!win || !win->swap_chain) {
        return DCOMP_ERR_INVALID_ARG;
    }
    const uint32_t w = std::max<uint32_t>(1u, width_px);
    const uint32_t h = std::max<uint32_t>(1u, height_px);

    DcompResult drain_res = dcomp_window_drain_gpu(win);
    if (drain_res != DCOMP_OK) {
        return drain_res;
    }

    dcomp_graphics_release_backbuffers(win);

    HRESULT hr = win->swap_chain->ResizeBuffers(
        kSwapChainBufferCount,
        w,
        h,
        DXGI_FORMAT_B8G8R8A8_UNORM,
        DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT
    );
    if (FAILED(hr)) {
        log_hr("IDXGISwapChain3::ResizeBuffers", hr);
        return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DXGI;
    }

    win->width_px = w;
    win->height_px = h;
    win->swapchain_width_px = w;
    win->swapchain_height_px = h;

    DcompResult acq = dcomp_graphics_acquire_backbuffers(win);
    dcomp_graphics_drain_info_queue(win);
    return acq;
}

DCOMP_API DcompResult dcomp_window_present_and_commit(DcompWindow* win, uint32_t sync_interval, uint32_t flags) {
    if (!win || !win->swap_chain || !win->dcomp_device) {
        return DCOMP_ERR_INVALID_ARG;
    }

    const uint32_t idx = win->swap_chain->GetCurrentBackBufferIndex();
    if (idx >= kSwapChainBufferCount || !win->backbuffers[idx]) {
        return DCOMP_ERR_INVALID_ARG;
    }

    // Ensure post_allocators[idx] is idle if caller didn't invoke prepare_backbuffer first
    if (win->backbuffer_states[idx] == BackbufferState::PresentedSkiaCachedRT) {
        DcompResult wait_res = dcomp_window_wait_for_backbuffer(win, idx);
        if (wait_res != DCOMP_OK) {
            return wait_res;
        }
    }

    // Skiko's Surface.flushAndSubmit leaves the backbuffer in D3D12_RESOURCE_STATE_RENDER_TARGET.
    // Transition explicitly to D3D12_RESOURCE_STATE_PRESENT before IDXGISwapChain::Present().
    DcompResult bar_res = submit_backbuffer_barrier(
        win,
        win->post_allocators[idx].Get(),
        idx,
        D3D12_RESOURCE_STATE_RENDER_TARGET,
        D3D12_RESOURCE_STATE_PRESENT
    );
    if (bar_res != DCOMP_OK) {
        return bar_res;
    }
    win->backbuffer_states[idx] = BackbufferState::PresentedSkiaCachedRT;

    HRESULT present_hr = win->swap_chain->Present(sync_interval, flags);

    // ALWAYS signal fence after ExecuteCommandLists so post_allocators[idx] is tracked even if Present fails
    DcompResult sig_res = signal_backbuffer_fence(win, idx);

    if (FAILED(present_hr)) {
        log_hr("IDXGISwapChain3::Present", present_hr);
        return dcomp_is_device_lost_hr(present_hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DXGI;
    }
    if (sig_res != DCOMP_OK) {
        return sig_res;
    }

    HRESULT commit_hr = win->dcomp_device->Commit();
    if (FAILED(commit_hr)) {
        log_hr("IDCompositionDesktopDevice::Commit", commit_hr);
        return dcomp_is_device_lost_hr(commit_hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DCOMP;
    }

    win->present_count.fetch_add(1, std::memory_order_relaxed);
    dcomp_graphics_drain_info_queue(win);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_commit_visuals(DcompWindow* win) {
    if (!win || !win->dcomp_device) {
        return DCOMP_ERR_INVALID_ARG;
    }
    HRESULT hr = win->dcomp_device->Commit();
    if (FAILED(hr)) {
        log_hr("dcomp_window_commit_visuals", hr);
        return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DCOMP;
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_recreate_graphics(DcompWindow* win, int32_t prefer_warp) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    dcomp_graphics_destroy(win);
    win->prefer_warp = (prefer_warp != 0);
    return dcomp_graphics_init(win);
}

DCOMP_API DcompResult dcomp_window_get_adapter_name(DcompWindow* win, uint16_t* buf, uint32_t buf_chars, uint32_t* out_chars) {
    if (!win || !out_chars) return DCOMP_ERR_INVALID_ARG;
    const uint32_t needed = static_cast<uint32_t>(win->adapter_name.size());
    *out_chars = needed;
    if (!buf || buf_chars == 0) {
        return DCOMP_OK;
    }
    if (buf_chars < needed + 1) {
        return DCOMP_ERR_BUFFER_TOO_SMALL;
    }
    std::memcpy(buf, win->adapter_name.c_str(), (needed + 1) * sizeof(wchar_t));
    return DCOMP_OK;
}

DCOMP_API uint32_t dcomp_window_poll_debug_errors(DcompWindow* win) {
    return dcomp_graphics_drain_info_queue(win);
}

DCOMP_API uint64_t dcomp_window_get_present_count(DcompWindow* win) {
    if (!win) return 0;
    return win->present_count.load(std::memory_order_relaxed);
}

} // extern "C"
