#include "dcomp_host_internal.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <utility>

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

static_assert(sizeof(DcompWindowConfig) == 56, "DcompWindowConfig must be 56 bytes on 64-bit Windows");
static_assert(offsetof(DcompWindowConfig, title_utf16) == 40);
static_assert(offsetof(DcompWindowConfig, initial_placement) == 48);

static_assert(sizeof(DcompD3D12Handles) == 56, "DcompD3D12Handles must be 56 bytes");
static_assert(offsetof(DcompD3D12Handles, dpi_scale) == 24);
static_assert(offsetof(DcompD3D12Handles, adapter_ptr) == 32);
static_assert(offsetof(DcompD3D12Handles, device_ptr) == 40);
static_assert(offsetof(DcompD3D12Handles, command_queue_ptr) == 48);

static_assert(sizeof(DcompWindowPlacement) == 24, "DcompWindowPlacement must be 24 bytes");
static_assert(offsetof(DcompWindowPlacement, mode) == 20);

DcompGlobalState g_state;

static bool is_device_lost_hr(HRESULT hr) {
    return hr == DXGI_ERROR_DEVICE_REMOVED ||
           hr == DXGI_ERROR_DEVICE_RESET ||
           hr == DXGI_ERROR_DEVICE_HUNG ||
           hr == DXGI_ERROR_DRIVER_INTERNAL_ERROR;
}

static void log_hr(const char* label, HRESULT hr) {
    std::fprintf(stderr, "[dcomp_host] %s failed: HRESULT=0x%08lX\n", label, static_cast<unsigned long>(hr));
    std::fflush(stderr);
}

static DcompResult map_hr(HRESULT hr, DcompResult otherwise) {
    return is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : otherwise;
}

static DcompResult fail(const char* label, HRESULT hr, DcompResult otherwise) {
    log_hr(label, hr);
    return map_hr(hr, otherwise);
}

static void try_enable_process_debug_layer() {
    if (g_state.debug_layer_activated) return;
    ComPtr<ID3D12Debug> debug_controller;
    HRESULT hr = D3D12GetDebugInterface(IID_PPV_ARGS(&debug_controller));
    if (FAILED(hr)) {
        log_hr("D3D12 debug layer requested, but D3D12GetDebugInterface", hr);
        return;
    }
    debug_controller->EnableDebugLayer();
    g_state.debug_layer_activated = true;
}

static void drain_info_queue(DcompWindow* win) {
    ID3D12InfoQueue* queue = win->core.info_queue.Get();
    if (!queue) return;
    const UINT64 count = queue->GetNumStoredMessagesAllowedByRetrievalFilter();
    for (UINT64 i = 0; i < count; ++i) {
        SIZE_T msg_len = 0;
        if (FAILED(queue->GetMessage(i, nullptr, &msg_len)) || msg_len == 0) {
            continue;
        }
        std::vector<uint8_t> buf(msg_len);
        auto* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
        if (FAILED(queue->GetMessage(i, msg, &msg_len)) || msg->Severity > D3D12_MESSAGE_SEVERITY_WARNING) {
            continue;
        }
        const bool is_error = msg->Severity != D3D12_MESSAGE_SEVERITY_WARNING;
        if (is_error) ++g_state.debug_error_count;
        std::fprintf(stderr, "[dcomp_host][D3D12 %s][id=%d] %s\n",
                     is_error ? "ERROR" : "WARN",
                     static_cast<int>(msg->ID),
                     msg->pDescription ? msg->pDescription : "(null)");
        std::fflush(stderr);
    }
    queue->ClearStoredMessages();
}

static void release_backbuffers(DcompWindow* win) {
    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        win->backbuffers[i].Reset();
        win->backbuffer_fence_values[i] = 0;
        win->backbuffer_needs_rt_barrier[i] = false;
    }
}

static DcompResult acquire_backbuffers(DcompWindow* win) {
    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        HRESULT hr = win->swap_chain->GetBuffer(i, IID_PPV_ARGS(&win->backbuffers[i]));
        if (FAILED(hr)) {
            release_backbuffers(win);
            return fail("IDXGISwapChain3::GetBuffer", hr, DCOMP_ERR_DXGI);
        }
    }
    return DCOMP_OK;
}

static HRESULT create_device(IDXGIAdapter1* adapter, D3D12Core& core) {
    HRESULT hr = D3D12CreateDevice(adapter, D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&core.device));
    if (FAILED(hr)) return hr;
    DXGI_ADAPTER_DESC1 desc{};
    adapter->GetDesc1(&desc);
    core.adapter = adapter;
    core.adapter_name = desc.Description;
    return S_OK;
}

static bool create_hardware_device(D3D12Core& core) {
    ComPtr<IDXGIAdapter1> candidate;
    for (UINT idx = 0;
         SUCCEEDED(core.dxgi_factory->EnumAdapters1(idx, candidate.ReleaseAndGetAddressOf()));
         ++idx) {
        DXGI_ADAPTER_DESC1 desc{};
        if (FAILED(candidate->GetDesc1(&desc)) || (desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) != 0) {
            continue;
        }
        HRESULT hr = create_device(candidate.Get(), core);
        if (SUCCEEDED(hr)) return true;
        // After a GPU reset this fails for as long as anything in the process still references the removed device.
        std::fprintf(stderr, "[dcomp_host] D3D12CreateDevice failed on \"%ls\": HRESULT=0x%08lX\n",
                     desc.Description, static_cast<unsigned long>(hr));
        std::fflush(stderr);
    }
    return false;
}

// On failure `core` is left partially built; callers discard it.
static DcompResult create_d3d12_core(bool prefer_warp, D3D12Core& core) {
    const bool use_debug = g_state.debug_layer && g_state.debug_layer_activated;

    HRESULT hr = CreateDXGIFactory2(use_debug ? DXGI_CREATE_FACTORY_DEBUG : 0, IID_PPV_ARGS(&core.dxgi_factory));
    if (FAILED(hr) && use_debug) {
        hr = CreateDXGIFactory2(0, IID_PPV_ARGS(&core.dxgi_factory));
    }
    if (FAILED(hr)) return fail("CreateDXGIFactory2", hr, DCOMP_ERR_DXGI);

    if (prefer_warp || !create_hardware_device(core)) {
        if (!prefer_warp) {
            std::fprintf(stderr, "[dcomp_host] No usable hardware adapter; falling back to WARP software rendering\n");
            std::fflush(stderr);
        }
        ComPtr<IDXGIAdapter1> warp_adapter;
        hr = core.dxgi_factory->EnumWarpAdapter(IID_PPV_ARGS(&warp_adapter));
        if (FAILED(hr)) return fail("EnumWarpAdapter", hr, DCOMP_ERR_DXGI);
        hr = create_device(warp_adapter.Get(), core);
        if (FAILED(hr)) return fail("D3D12CreateDevice(WARP)", hr, DCOMP_ERR_D3D12);
        core.is_warp = true;
    }

    if (use_debug && SUCCEEDED(core.device.As(&core.info_queue))) {
        core.info_queue->ClearStoredMessages();
    }

    core.skia_device_proxy.Attach(dcomp_create_skia_device_proxy(core.device.Get()));
    if (!core.skia_device_proxy) return DCOMP_ERR_OUT_OF_MEMORY;

    D3D12_COMMAND_QUEUE_DESC qdesc{};
    qdesc.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    hr = core.device->CreateCommandQueue(&qdesc, IID_PPV_ARGS(&core.command_queue));
    if (FAILED(hr)) return fail("CreateCommandQueue", hr, DCOMP_ERR_D3D12);

    core.fence_event.reset(CreateEventW(nullptr, FALSE, FALSE, nullptr));
    core.device_removed_event.reset(CreateEventW(nullptr, TRUE, FALSE, nullptr));
    if (!core.fence_event || !core.device_removed_event) return DCOMP_ERR_WIN32;

    hr = core.device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&core.fence));
    if (FAILED(hr)) return fail("CreateFence", hr, DCOMP_ERR_D3D12);
    // Device removal signals every fence to UINT64_MAX, which is how an idle window learns about it.
    hr = core.fence->SetEventOnCompletion(UINT64_MAX, core.device_removed_event.get());
    if (FAILED(hr)) return fail("SetEventOnCompletion(device removed)", hr, DCOMP_ERR_D3D12);

    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        hr = core.device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&core.pre_allocators[i]));
        if (SUCCEEDED(hr)) {
            hr = core.device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&core.post_allocators[i]));
        }
        if (FAILED(hr)) return fail("CreateCommandAllocator", hr, DCOMP_ERR_D3D12);
    }
    hr = core.device->CreateCommandList(
        0, D3D12_COMMAND_LIST_TYPE_DIRECT, core.pre_allocators[0].Get(), nullptr, IID_PPV_ARGS(&core.barrier_cmd_list)
    );
    if (FAILED(hr)) return fail("CreateCommandList(barrier)", hr, DCOMP_ERR_D3D12);
    core.barrier_cmd_list->Close();
    return DCOMP_OK;
}

// Null when nothing was prewarmed or prewarming failed.
static std::unique_ptr<D3D12Core> claim_prewarmed_core() {
    if (g_state.prewarm_thread.joinable()) {
        g_state.prewarm_thread.join();
    }
    return std::move(g_state.prewarmed);
}

static DcompResult build_graphics(DcompWindow* win, bool prefer_warp) {
    if (std::unique_ptr<D3D12Core> prewarmed = claim_prewarmed_core()) {
        win->core = std::move(*prewarmed);
    } else {
        DcompResult res = create_d3d12_core(prefer_warp, win->core);
        if (res != DCOMP_OK) return res;
    }

    // Flip-model premultiplied-alpha waitable composition swapchain
    DXGI_SWAP_CHAIN_DESC1 sc_desc{};
    sc_desc.Width = std::max<uint32_t>(1u, win->width_px);
    sc_desc.Height = std::max<uint32_t>(1u, win->height_px);
    sc_desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    sc_desc.SampleDesc.Count = 1;
    sc_desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sc_desc.BufferCount = kSwapChainBufferCount;
    sc_desc.Scaling = DXGI_SCALING_STRETCH;
    sc_desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    sc_desc.AlphaMode = DXGI_ALPHA_MODE_PREMULTIPLIED;
    sc_desc.Flags = DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT;

    ComPtr<IDXGISwapChain1> sc1;
    HRESULT hr = win->core.dxgi_factory->CreateSwapChainForComposition(
        win->core.command_queue.Get(), &sc_desc, nullptr, &sc1
    );
    if (FAILED(hr)) return fail("CreateSwapChainForComposition", hr, DCOMP_ERR_DXGI);
    hr = sc1.As(&win->swap_chain);
    if (FAILED(hr)) return fail("QueryInterface(IDXGISwapChain3)", hr, DCOMP_ERR_DXGI);
    win->swapchain_width_px = sc_desc.Width;
    win->swapchain_height_px = sc_desc.Height;

    hr = win->swap_chain->SetMaximumFrameLatency(kMaxFrameLatency);
    if (FAILED(hr)) log_hr("SetMaximumFrameLatency", hr);
    win->frame_latency_waitable = win->swap_chain->GetFrameLatencyWaitableObject();

    DcompResult res = acquire_backbuffers(win);
    if (res != DCOMP_OK) return res;

    hr = DCompositionCreateDevice2(nullptr, IID_PPV_ARGS(&win->dcomp_device));
    if (FAILED(hr)) return fail("DCompositionCreateDevice2", hr, DCOMP_ERR_DCOMP);
    hr = win->dcomp_device->CreateTargetForHwnd(win->hwnd, TRUE, &win->dcomp_target);
    if (FAILED(hr)) return fail("CreateTargetForHwnd", hr, DCOMP_ERR_DCOMP);

    // Bottom to top: underlay planes, Compose, overlay planes
    if (FAILED(hr = win->dcomp_device->CreateVisual(&win->root_visual)) ||
        FAILED(hr = win->dcomp_device->CreateVisual(&win->underlay_root_visual)) ||
        FAILED(hr = win->dcomp_device->CreateVisual(&win->compose_visual)) ||
        FAILED(hr = win->dcomp_device->CreateVisual(&win->overlay_root_visual)) ||
        FAILED(hr = win->compose_visual->SetContent(win->swap_chain.Get())) ||
        FAILED(hr = win->root_visual->AddVisual(win->underlay_root_visual.Get(), TRUE, nullptr)) ||
        FAILED(hr = win->root_visual->AddVisual(win->compose_visual.Get(), TRUE, win->underlay_root_visual.Get())) ||
        FAILED(hr = win->root_visual->AddVisual(win->overlay_root_visual.Get(), TRUE, win->compose_visual.Get())) ||
        FAILED(hr = win->dcomp_target->SetRoot(win->root_visual.Get()))) {
        return fail("DirectComposition visual tree setup", hr, DCOMP_ERR_DCOMP);
    }

    res = dcomp_planes_rebuild_visual_tree(win);
    if (res != DCOMP_OK) return res;

    hr = win->dcomp_device->Commit();
    if (FAILED(hr)) return fail("IDCompositionDesktopDevice::Commit (init)", hr, DCOMP_ERR_DCOMP);

    drain_info_queue(win);
    return DCOMP_OK;
}

DcompResult dcomp_graphics_init(DcompWindow* win, bool prefer_warp) {
    DcompResult res = build_graphics(win, prefer_warp);
    if (res != DCOMP_OK) dcomp_graphics_destroy(win);
    return res;
}

static DcompResult wait_fence_value(D3D12Core& core, uint64_t target) {
    uint64_t completed = core.fence->GetCompletedValue();
    if (completed < target) {
        HRESULT hr = core.fence->SetEventOnCompletion(target, core.fence_event.get());
        if (FAILED(hr)) return map_hr(hr, DCOMP_ERR_D3D12);
        if (WaitForSingleObject(core.fence_event.get(), INFINITE) != WAIT_OBJECT_0) {
            return DCOMP_ERR_WIN32;
        }
        completed = core.fence->GetCompletedValue();
    }
    return completed == UINT64_MAX ? DCOMP_ERR_DEVICE_LOST : DCOMP_OK;
}

static DcompResult drain_gpu(D3D12Core& core) {
    const uint64_t target = ++core.fence_value;
    HRESULT hr = core.command_queue->Signal(core.fence.Get(), target);
    if (FAILED(hr)) return map_hr(hr, DCOMP_ERR_D3D12);
    return wait_fence_value(core, target);
}

// Safe on partially built graphics (init failure path).
void dcomp_graphics_destroy(DcompWindow* win) {
    if (win->swap_chain) {
        drain_gpu(win->core);
    }
    drain_info_queue(win);

    dcomp_planes_detach_all(win);
    if (win->dcomp_target) {
        win->dcomp_target->SetRoot(nullptr);
    }
    if (win->compose_visual) {
        win->compose_visual->SetContent(nullptr);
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

    if (win->frame_latency_waitable) {
        CloseHandle(win->frame_latency_waitable);
        win->frame_latency_waitable = nullptr;
    }
    release_backbuffers(win);
    win->swap_chain.Reset();
    win->swapchain_width_px = 0;
    win->swapchain_height_px = 0;
    // Move assignment releases in declaration order, device first. Destroying a local releases in reverse; the
    // exchange also resets the plain members (is_warp, fence_value) that a move would leave behind.
    { [[maybe_unused]] D3D12Core dead = std::exchange(win->core, D3D12Core{}); }
}

static DcompResult submit_backbuffer_barrier(
    DcompWindow* win,
    ID3D12CommandAllocator* alloc,
    uint32_t index,
    D3D12_RESOURCE_STATES before,
    D3D12_RESOURCE_STATES after
) {
    ID3D12GraphicsCommandList* list = win->core.barrier_cmd_list.Get();
    HRESULT hr = alloc->Reset();
    if (FAILED(hr)) return map_hr(hr, DCOMP_ERR_D3D12);
    hr = list->Reset(alloc, nullptr);
    if (FAILED(hr)) return map_hr(hr, DCOMP_ERR_D3D12);

    D3D12_RESOURCE_BARRIER barrier{};
    barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    barrier.Transition.pResource = win->backbuffers[index].Get();
    barrier.Transition.StateBefore = before;
    barrier.Transition.StateAfter = after;
    barrier.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    list->ResourceBarrier(1, &barrier);

    hr = list->Close();
    if (FAILED(hr)) return map_hr(hr, DCOMP_ERR_D3D12);

    ID3D12CommandList* lists[] = { list };
    win->core.command_queue->ExecuteCommandLists(1, lists);
    return DCOMP_OK;
}

static DcompResult signal_backbuffer_fence(DcompWindow* win, uint32_t idx) {
    const uint64_t signal_val = ++win->core.fence_value;
    HRESULT hr = win->core.command_queue->Signal(win->core.fence.Get(), signal_val);
    if (FAILED(hr)) return fail("ID3D12CommandQueue::Signal", hr, DCOMP_ERR_D3D12);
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
    // Fails with RPC_E_CHANGED_MODE on a thread that is already MTA; that apartment is not ours to uninitialize.
    g_state.com_initialized = SUCCEEDED(CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE));

    g_state.debug_layer = (flags & DCOMP_INIT_FLAG_DEBUG_LAYER) != 0;
    g_state.prefer_warp = (flags & DCOMP_INIT_FLAG_PREFER_WARP) != 0;
    if (g_state.debug_layer) {
        try_enable_process_debug_layer();
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_prewarm_d3d12_async(void) {
    claim_prewarmed_core().reset();
    g_state.prewarm_thread = std::thread([] {
        const HRESULT com_hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        auto core = std::make_unique<D3D12Core>();
        if (create_d3d12_core(g_state.prefer_warp, *core) == DCOMP_OK) {
            g_state.prewarmed = std::move(core);
        }
        core.reset();
        if (SUCCEEDED(com_hr)) {
            CoUninitialize();
        }
    });
    return DCOMP_OK;
}

DCOMP_API void dcomp_global_shutdown(void) {
    claim_prewarmed_core().reset();
    if (g_state.com_initialized) {
        CoUninitialize();
        g_state.com_initialized = false;
    }
}

DCOMP_API uint32_t dcomp_get_debug_error_count(void) {
    return g_state.debug_error_count;
}

DCOMP_API void dcomp_reset_debug_error_count(void) {
    g_state.debug_error_count = 0;
}

DCOMP_API int32_t dcomp_is_dxgi_debug_available(void) {
    ComPtr<IDXGIDebug1> dxgi_debug;
    return SUCCEEDED(DXGIGetDebugInterface1(0, IID_PPV_ARGS(&dxgi_debug))) ? 1 : 0;
}

DCOMP_API int32_t dcomp_window_is_debug_layer_active(DcompWindow* win) {
    return (win && win->core.info_queue) ? 1 : 0;
}

// DCOMP_ERR_NOT_FOUND = the DXGI debug runtime is not installed, so nothing was measured.
DCOMP_API DcompResult dcomp_report_live_objects(uint32_t* out_live_count) {
    if (!out_live_count) return DCOMP_ERR_INVALID_ARG;
    *out_live_count = 0;
    claim_prewarmed_core().reset();

    ComPtr<IDXGIDebug1> dxgi_debug;
    ComPtr<IDXGIInfoQueue> queue;
    if (FAILED(DXGIGetDebugInterface1(0, IID_PPV_ARGS(&dxgi_debug))) ||
        FAILED(DXGIGetDebugInterface1(0, IID_PPV_ARGS(&queue)))) {
        return DCOMP_ERR_NOT_FOUND;
    }

    queue->ClearStoredMessages(DXGI_DEBUG_ALL);
    HRESULT hr = dxgi_debug->ReportLiveObjects(
        DXGI_DEBUG_ALL,
        static_cast<DXGI_DEBUG_RLO_FLAGS>(DXGI_DEBUG_RLO_DETAIL | DXGI_DEBUG_RLO_IGNORE_INTERNAL)
    );
    if (FAILED(hr)) return fail("IDXGIDebug1::ReportLiveObjects", hr, DCOMP_ERR_DXGI);

    const UINT64 count = queue->GetNumStoredMessages(DXGI_DEBUG_ALL);
    for (UINT64 i = 0; i < count; ++i) {
        SIZE_T len = 0;
        if (FAILED(queue->GetMessage(DXGI_DEBUG_ALL, i, nullptr, &len)) || len == 0) {
            continue;
        }
        std::vector<uint8_t> buf(len);
        auto* msg = reinterpret_cast<DXGI_INFO_QUEUE_MESSAGE*>(buf.data());
        if (FAILED(queue->GetMessage(DXGI_DEBUG_ALL, i, msg, &len)) ||
            msg->Severity > DXGI_INFO_QUEUE_MESSAGE_SEVERITY_WARNING) {
            continue;
        }
        ++*out_live_count;
        std::fprintf(stderr, "[dcomp_host][LIVE OBJECT][sev=%d] %s\n",
                     static_cast<int>(msg->Severity),
                     msg->pDescription ? msg->pDescription : "(null)");
        std::fflush(stderr);
    }
    queue->ClearStoredMessages(DXGI_DEBUG_ALL);
    return DCOMP_OK;
}

DCOMP_API uint32_t dcomp_window_get_backend_type(DcompWindow* win) {
    (void)win;
    return DCOMP_BACKEND_D3D12;
}

DCOMP_API DcompResult dcomp_window_get_d3d12_handles(DcompWindow* win, DcompD3D12Handles* out_handles) {
    if (!win || !out_handles || out_handles->struct_size < sizeof(DcompD3D12Handles)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (!win->swap_chain) {
        return DCOMP_ERR_D3D12;
    }
    out_handles->buffer_count = kSwapChainBufferCount;
    out_handles->dxgi_format = static_cast<uint32_t>(DXGI_FORMAT_B8G8R8A8_UNORM);
    out_handles->is_warp = win->core.is_warp ? 1u : 0u;
    out_handles->width_px = win->swapchain_width_px;
    out_handles->height_px = win->swapchain_height_px;
    out_handles->dpi_scale = win->dpi_scale;
    out_handles->reserved = 0;
    out_handles->adapter_ptr = ptr_to_u64(win->core.adapter.Get());
    out_handles->device_ptr = ptr_to_u64(win->core.device.Get());
    out_handles->command_queue_ptr = ptr_to_u64(win->core.command_queue.Get());
    return DCOMP_OK;
}

DCOMP_API uint64_t dcomp_window_get_skia_device(DcompWindow* win) {
    return win ? ptr_to_u64(win->core.skia_device_proxy.Get()) : 0;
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

DCOMP_API DcompResult dcomp_window_prepare_backbuffer(DcompWindow* win, uint32_t index) {
    if (!win || index >= kSwapChainBufferCount || !win->backbuffers[index]) return DCOMP_ERR_INVALID_ARG;
    DcompResult res = wait_fence_value(win->core, win->backbuffer_fence_values[index]);
    if (res != DCOMP_OK || !win->backbuffer_needs_rt_barrier[index]) {
        return res;
    }
    res = submit_backbuffer_barrier(
        win,
        win->core.pre_allocators[index].Get(),
        index,
        D3D12_RESOURCE_STATE_PRESENT,
        D3D12_RESOURCE_STATE_RENDER_TARGET
    );
    if (res != DCOMP_OK) return res;
    win->backbuffer_needs_rt_barrier[index] = false;
    // Fence the pre-barrier now: a frame that aborts before present must not let its allocator be reset in flight.
    return signal_backbuffer_fence(win, index);
}

DCOMP_API DcompResult dcomp_window_resize_swapchain(DcompWindow* win, uint32_t width_px, uint32_t height_px) {
    if (!win || !win->swap_chain) {
        return DCOMP_ERR_INVALID_ARG;
    }
    const uint32_t w = std::max<uint32_t>(1u, width_px);
    const uint32_t h = std::max<uint32_t>(1u, height_px);

    DcompResult drain_res = drain_gpu(win->core);
    if (drain_res != DCOMP_OK) {
        return drain_res;
    }
    release_backbuffers(win);

    HRESULT hr = win->swap_chain->ResizeBuffers(
        kSwapChainBufferCount,
        w,
        h,
        DXGI_FORMAT_B8G8R8A8_UNORM,
        DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT
    );
    if (FAILED(hr)) return fail("IDXGISwapChain3::ResizeBuffers", hr, DCOMP_ERR_DXGI);
    win->swapchain_width_px = w;
    win->swapchain_height_px = h;

    DcompResult acq = acquire_backbuffers(win);
    drain_info_queue(win);
    return acq;
}

// The current backbuffer must have gone through dcomp_window_prepare_backbuffer since it was last presented.
DCOMP_API DcompResult dcomp_window_present_and_commit(DcompWindow* win, uint32_t sync_interval) {
    if (!win || !win->swap_chain) {
        return DCOMP_ERR_INVALID_ARG;
    }
    const uint32_t idx = win->swap_chain->GetCurrentBackBufferIndex();
    if (!win->backbuffers[idx]) {
        return DCOMP_ERR_INVALID_ARG;
    }

    // Skiko's Surface.flushAndSubmit leaves the backbuffer in RENDER_TARGET; Present requires PRESENT.
    DcompResult bar_res = submit_backbuffer_barrier(
        win,
        win->core.post_allocators[idx].Get(),
        idx,
        D3D12_RESOURCE_STATE_RENDER_TARGET,
        D3D12_RESOURCE_STATE_PRESENT
    );
    if (bar_res != DCOMP_OK) {
        return bar_res;
    }
    win->backbuffer_needs_rt_barrier[idx] = true;

    HRESULT present_hr = win->swap_chain->Present(sync_interval, 0);

    // Signal even if Present failed: the barrier list was executed and its allocator must be tracked.
    DcompResult sig_res = signal_backbuffer_fence(win, idx);

    if (FAILED(present_hr)) return fail("IDXGISwapChain3::Present", present_hr, DCOMP_ERR_DXGI);
    if (sig_res != DCOMP_OK) return sig_res;

    HRESULT commit_hr = win->dcomp_device->Commit();
    if (FAILED(commit_hr)) return fail("IDCompositionDesktopDevice::Commit", commit_hr, DCOMP_ERR_DCOMP);

    drain_info_queue(win);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_commit_visuals(DcompWindow* win) {
    if (!win || !win->dcomp_device) {
        return DCOMP_ERR_INVALID_ARG;
    }
    // The DComp device has no rendering device, so Commit() cannot report D3D12 device removal.
    if (win->core.fence->GetCompletedValue() == UINT64_MAX) {
        return DCOMP_ERR_DEVICE_LOST;
    }
    HRESULT hr = win->dcomp_device->Commit();
    if (FAILED(hr)) return fail("IDCompositionDesktopDevice::Commit (visuals)", hr, DCOMP_ERR_DCOMP);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_recreate_graphics(DcompWindow* win, int32_t prefer_warp) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    dcomp_graphics_destroy(win);
    return dcomp_graphics_init(win, prefer_warp != 0);
}

DCOMP_API DcompResult dcomp_window_get_adapter_name(DcompWindow* win, uint16_t* buf, uint32_t buf_chars, uint32_t* out_chars) {
    if (!win || !out_chars) return DCOMP_ERR_INVALID_ARG;
    const std::wstring& name = win->core.adapter_name;
    const uint32_t needed = static_cast<uint32_t>(name.size());
    *out_chars = needed;
    if (!buf || buf_chars == 0) {
        return DCOMP_OK;
    }
    if (buf_chars < needed + 1) {
        return DCOMP_ERR_BUFFER_TOO_SMALL;
    }
    std::memcpy(buf, name.c_str(), (needed + 1) * sizeof(wchar_t));
    return DCOMP_OK;
}

} // extern "C"
