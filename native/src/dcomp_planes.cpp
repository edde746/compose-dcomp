#include "dcomp_host_internal.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <tuple>

static IDCompositionVisual2* layer_root_for(DcompWindow* win, DcompPlaneLayer layer) {
    if (!win) return nullptr;
    return (layer == DCOMP_PLANE_OVERLAY) ? win->overlay_root_visual.Get() : win->underlay_root_visual.Get();
}

static std::vector<DcompPlane*>& plane_list_for(DcompWindow* win, DcompPlaneLayer layer) {
    return (layer == DCOMP_PLANE_OVERLAY) ? win->overlay_planes : win->underlay_planes;
}

static void sort_planes_stable(std::vector<DcompPlane*>& list) {
    std::stable_sort(list.begin(), list.end(), [](const DcompPlane* a, const DcompPlane* b) {
        return std::tie(a->z_order, a->seq) < std::tie(b->z_order, b->seq);
    });
}

static DcompResult insert_plane_sorted(DcompWindow* win, DcompPlane* plane) {
    if (!win || !plane || !plane->visual || !plane->visible) return DCOMP_OK;
    IDCompositionVisual2* root = layer_root_for(win, plane->layer);
    if (!root) return DCOMP_ERR_DCOMP;

    auto& list = plane_list_for(win, plane->layer);
    IDCompositionVisual* insert_after = nullptr;
    // Stop at `other == plane` so toggling visibility preserves exact relative order among equal z_order planes!
    for (DcompPlane* other : list) {
        if (other == plane) break;
        if (other && other->attached && other->visual) {
            insert_after = other->visual.Get();
        }
    }
    HRESULT hr = insert_after
        ? root->AddVisual(plane->visual.Get(), TRUE, insert_after)
        : root->AddVisual(plane->visual.Get(), FALSE, nullptr);
    if (FAILED(hr)) {
        plane->attached = false;
        return DCOMP_ERR_DCOMP;
    }
    plane->attached = true;
    return DCOMP_OK;
}

void dcomp_planes_detach_all(DcompWindow* win, bool clear_cross_device_content) {
    if (!win) return;
    auto detach_list = [&](std::vector<DcompPlane*>& list, IDCompositionVisual2* root) {
        for (DcompPlane* p : list) {
            if (!p) continue;
            if (p->visual) {
                p->visual->SetContent(nullptr);
                p->visual->RemoveAllVisuals();
                if (p->attached && root) {
                    root->RemoveVisual(p->visual.Get());
                }
            }
            p->attached = false;
            p->visual.Reset();
            if (clear_cross_device_content) {
                // Swapchains and external visuals bound to a destroyed D3D12/DComp device cannot
                // survive graphics recreation and must not pin the old device alive.
                p->content_swapchain.Reset();
                p->child_visual.Reset();
            }
        }
    };
    detach_list(win->underlay_planes, win->underlay_root_visual.Get());
    detach_list(win->overlay_planes, win->overlay_root_visual.Get());
}

void dcomp_planes_orphan_all(DcompWindow* win) {
    if (!win) return;
    dcomp_planes_detach_all(win, /*clear_cross_device_content=*/true);
    for (DcompPlane* p : win->underlay_planes) {
        if (p) p->owner = nullptr;
    }
    for (DcompPlane* p : win->overlay_planes) {
        if (p) p->owner = nullptr;
    }
    win->underlay_planes.clear();
    win->overlay_planes.clear();
}

DcompResult dcomp_planes_rebuild_visual_tree(DcompWindow* win) {
    if (!win || !win->dcomp_device) return DCOMP_ERR_INVALID_ARG;
    auto rebuild_list = [&](std::vector<DcompPlane*>& list) -> DcompResult {
        sort_planes_stable(list);
        for (DcompPlane* p : list) {
            if (!p) continue;
            if (FAILED(win->dcomp_device->CreateVisual(&p->visual))) {
                return DCOMP_ERR_DCOMP;
            }
            if (p->content_swapchain) {
                if (FAILED(p->visual->SetContent(p->content_swapchain.Get()))) {
                    p->content_swapchain.Reset();
                }
            } else if (p->child_visual) {
                if (FAILED(p->visual->AddVisual(p->child_visual.Get(), FALSE, nullptr))) {
                    p->child_visual.Reset();
                }
            }
            if (p->has_bounds) {
                dcomp_plane_set_bounds(
                    p,
                    p->bounds_x, p->bounds_y, p->bounds_w, p->bounds_h,
                    p->clip_l, p->clip_t, p->clip_r, p->clip_b
                );
            }
            p->attached = false;
            if (p->visible) {
                DcompResult ins = insert_plane_sorted(win, p);
                if (ins != DCOMP_OK) return ins;
            }
        }
        return DCOMP_OK;
    };
    DcompResult r1 = rebuild_list(win->underlay_planes);
    if (r1 != DCOMP_OK) return r1;
    return rebuild_list(win->overlay_planes);
}

static DcompResult synth_acquire_buffers_and_rtvs(DcompSyntheticUnderlay* synth) {
    D3D12_CPU_DESCRIPTOR_HANDLE rtv_handle = synth->rtv_heap->GetCPUDescriptorHandleForHeapStart();
    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        HRESULT hr = synth->swap_chain->GetBuffer(i, IID_PPV_ARGS(&synth->backbuffers[i]));
        if (FAILED(hr)) {
            for (uint32_t j = 0; j < i; ++j) {
                synth->backbuffers[j].Reset();
                synth->backbuffer_fence_values[j] = 0;
            }
            return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DXGI;
        }
        synth->device->CreateRenderTargetView(synth->backbuffers[i].Get(), nullptr, rtv_handle);
        rtv_handle.ptr += synth->rtv_descriptor_size;
        synth->backbuffer_fence_values[i] = 0;
    }
    return DCOMP_OK;
}

// How long resize waits for the synthetic underlay's queue to go idle before it leaves the resize to a later
// render_frame. Its queue may wait for DWM to give back a buffer, and on WARP (whose frames DWM copies across adapters)
// DWM may give none back until the window shows: resize runs on the UI thread, which shows the window.
constexpr DWORD kSynthResizeIdleWaitMs = 100;

// True once the fence reached target, waiting up to timeout_ms (INFINITE: no bound). A wait that timed out leaves an
// event registration behind that signals fence_event later, so the fence's value decides, never the event alone.
static bool synth_wait_fence(DcompSyntheticUnderlay* synth, uint64_t target, DWORD timeout_ms) {
    const ULONGLONG start = GetTickCount64();
    for (;;) {
        const uint64_t completed = synth->fence->GetCompletedValue();
        if (completed == UINT64_MAX) return false;
        if (completed >= target) return true;
        DWORD wait_ms = INFINITE;
        if (timeout_ms != INFINITE) {
            const ULONGLONG elapsed = GetTickCount64() - start;
            if (elapsed >= timeout_ms) return false;
            wait_ms = static_cast<DWORD>(timeout_ms - elapsed);
        }
        if (FAILED(synth->fence->SetEventOnCompletion(target, synth->fence_event))) return false;
        const DWORD r = WaitForSingleObject(synth->fence_event, wait_ms);
        if (r != WAIT_OBJECT_0 && r != WAIT_TIMEOUT) return false;
    }
}

// True once everything submitted to the queue so far ran (each frame's work and present ends with a signal of
// ++fence_value), waiting up to timeout_ms.
static bool synth_wait_idle(DcompSyntheticUnderlay* synth, DWORD timeout_ms) {
    if (!synth || !synth->fence || !synth->fence_event) return false;
    return synth_wait_fence(synth, synth->fence_value, timeout_ms);
}

static void synth_drain_gpu(DcompSyntheticUnderlay* synth) {
    synth_wait_idle(synth, INFINITE);
}

// Applies a pending resize once the queue is idle within timeout_ms; otherwise leaves it pending (DCOMP_OK).
static DcompResult synth_apply_pending_resize(DcompSyntheticUnderlay* synth, DWORD timeout_ms) {
    if (synth->pending_width == 0) return DCOMP_OK;
    if (synth->fence->GetCompletedValue() == UINT64_MAX) return DCOMP_ERR_DEVICE_LOST;
    if (!synth_wait_idle(synth, timeout_ms)) {
        return synth->fence->GetCompletedValue() == UINT64_MAX ? DCOMP_ERR_DEVICE_LOST : DCOMP_OK;
    }
    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        synth->backbuffers[i].Reset();
        synth->backbuffer_fence_values[i] = 0;
    }
    const uint32_t w = synth->pending_width;
    const uint32_t h = synth->pending_height;
    synth->pending_width = 0;
    synth->pending_height = 0;
    HRESULT hr = synth->swap_chain->ResizeBuffers(kSwapChainBufferCount, w, h, DXGI_FORMAT_B8G8R8A8_UNORM, 0);
    if (FAILED(hr)) {
        return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DXGI;
    }
    synth->width = w;
    synth->height = h;
    return synth_acquire_buffers_and_rtvs(synth);
}

extern "C" {

DCOMP_API DcompResult dcomp_plane_create(DcompWindow* win, int32_t layer, int32_t z_order, DcompPlane** out_plane) {
    if (!win || !out_plane || !win->dcomp_device) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_plane = nullptr;

    auto* plane = new (std::nothrow) DcompPlane();
    if (!plane) return DCOMP_ERR_OUT_OF_MEMORY;

    plane->owner = win;
    plane->layer = (layer == DCOMP_PLANE_OVERLAY) ? DCOMP_PLANE_OVERLAY : DCOMP_PLANE_UNDERLAY;
    plane->z_order = z_order;
    plane->seq = g_state.plane_seq_gen.fetch_add(1, std::memory_order_relaxed) + 1;
    plane->visible = true;

    HRESULT hr = win->dcomp_device->CreateVisual(&plane->visual);
    if (FAILED(hr)) {
        delete plane;
        return DCOMP_ERR_DCOMP;
    }

    auto& list = plane_list_for(win, plane->layer);
    list.push_back(plane);
    sort_planes_stable(list);

    DcompResult ins = insert_plane_sorted(win, plane);
    if (ins != DCOMP_OK) {
        list.erase(std::remove(list.begin(), list.end(), plane), list.end());
        plane->visual.Reset();
        delete plane;
        return ins;
    }
    *out_plane = plane;
    return DCOMP_OK;
}

DCOMP_API void dcomp_plane_destroy(DcompPlane* plane) {
    if (!plane) return;
    DcompWindow* win = plane->owner;
    if (win) {
        IDCompositionVisual2* root = layer_root_for(win, plane->layer);
        if (plane->visual) {
            plane->visual->SetContent(nullptr);
            plane->visual->RemoveAllVisuals();
            if (plane->attached && root) {
                root->RemoveVisual(plane->visual.Get());
            }
        }
        auto& list = plane_list_for(win, plane->layer);
        list.erase(std::remove(list.begin(), list.end(), plane), list.end());
        // Caller marks visuals dirty / commits in the frame loop (avoid flushing half-updated frames).
    }
    plane->owner = nullptr;
    plane->attached = false;
    plane->child_visual.Reset();
    plane->content_swapchain.Reset();
    plane->visual.Reset();
    delete plane;
}

DCOMP_API DcompResult dcomp_plane_set_content_swapchain(DcompPlane* plane, uint64_t idxgi_swapchain_ptr) {
    if (!plane) return DCOMP_ERR_INVALID_ARG;

    if (idxgi_swapchain_ptr == 0) {
        if (plane->visual) {
            if (plane->child_visual) {
                plane->visual->RemoveVisual(plane->child_visual.Get());
            }
            plane->visual->SetContent(nullptr);
        }
        plane->child_visual.Reset();
        plane->content_swapchain.Reset();
        return DCOMP_OK;
    }

    if (!plane->visual) return DCOMP_ERR_INVALID_ARG;

    if (plane->child_visual) {
        plane->visual->RemoveVisual(plane->child_visual.Get());
        plane->child_visual.Reset();
    }

    IUnknown* sc = u64_to_ptr<IUnknown>(idxgi_swapchain_ptr);
    HRESULT hr = plane->visual->SetContent(sc);
    if (FAILED(hr)) {
        return DCOMP_ERR_DCOMP;
    }
    plane->content_swapchain = sc;
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_plane_set_content_visual(DcompPlane* plane, uint64_t idcomp_visual_ptr) {
    if (!plane) return DCOMP_ERR_INVALID_ARG;

    if (idcomp_visual_ptr == 0) {
        if (plane->visual) {
            plane->visual->SetContent(nullptr);
            if (plane->child_visual) {
                plane->visual->RemoveVisual(plane->child_visual.Get());
            }
        }
        plane->content_swapchain.Reset();
        plane->child_visual.Reset();
        return DCOMP_OK;
    }

    if (!plane->visual) return DCOMP_ERR_INVALID_ARG;

    plane->content_swapchain.Reset();
    plane->visual->SetContent(nullptr);
    if (plane->child_visual) {
        plane->visual->RemoveVisual(plane->child_visual.Get());
        plane->child_visual.Reset();
    }

    auto* child = u64_to_ptr<IDCompositionVisual>(idcomp_visual_ptr);
    HRESULT hr = plane->visual->AddVisual(child, FALSE, nullptr);
    if (FAILED(hr)) {
        return DCOMP_ERR_DCOMP;
    }
    plane->child_visual = child;
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_plane_set_bounds(
    DcompPlane* plane,
    float x,
    float y,
    float width,
    float height,
    float clip_left,
    float clip_top,
    float clip_right,
    float clip_bottom
) {
    if (!plane) return DCOMP_ERR_INVALID_ARG;
    if (!std::isfinite(x) || !std::isfinite(y) || !std::isfinite(width) || !std::isfinite(height) ||
        !std::isfinite(clip_left) || !std::isfinite(clip_top) || !std::isfinite(clip_right) || !std::isfinite(clip_bottom)) {
        return DCOMP_ERR_INVALID_ARG;
    }

    plane->has_bounds = true;
    plane->bounds_x = x;
    plane->bounds_y = y;
    plane->bounds_w = width;
    plane->bounds_h = height;
    plane->clip_l = clip_left;
    plane->clip_t = clip_top;
    plane->clip_r = clip_right;
    plane->clip_b = clip_bottom;

    if (!plane->visual) return DCOMP_OK;

    HRESULT hr1 = plane->visual->SetOffsetX(x);
    HRESULT hr2 = plane->visual->SetOffsetY(y);

    D2D_RECT_F local_clip{};
    const float cl = std::max(clip_left, x);
    const float ct = std::max(clip_top, y);
    const float cr = std::min(clip_right, x + std::max(0.0f, width));
    const float cb = std::min(clip_bottom, y + std::max(0.0f, height));
    if (cr <= cl || cb <= ct) {
        local_clip = D2D_RECT_F{0.0f, 0.0f, 0.0f, 0.0f};
    } else {
        local_clip = D2D_RECT_F{cl - x, ct - y, cr - x, cb - y};
    }
    HRESULT hr3 = plane->visual->SetClip(local_clip);
    return (SUCCEEDED(hr1) && SUCCEEDED(hr2) && SUCCEEDED(hr3)) ? DCOMP_OK : DCOMP_ERR_DCOMP;
}

DCOMP_API DcompResult dcomp_plane_set_visible(DcompPlane* plane, int32_t visible) {
    if (!plane || !plane->owner || !plane->visual) return DCOMP_ERR_INVALID_ARG;
    const bool want = (visible != 0);
    IDCompositionVisual2* root = layer_root_for(plane->owner, plane->layer);
    if (!root) return DCOMP_ERR_DCOMP;

    if (want) {
        plane->visible = true;
        if (!plane->attached) {
            return insert_plane_sorted(plane->owner, plane);
        }
        return DCOMP_OK;
    } else {
        plane->visible = false;
        if (plane->attached) {
            HRESULT hr = root->RemoveVisual(plane->visual.Get());
            if (FAILED(hr)) return DCOMP_ERR_DCOMP;
            plane->attached = false;
        }
        return DCOMP_OK;
    }
}

DCOMP_API uint64_t dcomp_plane_get_native_visual(DcompPlane* plane) {
    if (!plane || !plane->visual) return 0;
    return ptr_to_u64(plane->visual.Get());
}

DCOMP_API DcompResult dcomp_synth_underlay_create(DcompWindow* win, uint32_t width, uint32_t height, DcompSyntheticUnderlay** out_synth) {
    if (!win || !out_synth || !win->device || !win->dxgi_factory) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_synth = nullptr;

    auto* synth = new (std::nothrow) DcompSyntheticUnderlay();
    if (!synth) return DCOMP_ERR_OUT_OF_MEMORY;

    synth->device = win->device;
    synth->dxgi_factory = win->dxgi_factory;
    synth->width = std::max<uint32_t>(1u, width);
    synth->height = std::max<uint32_t>(1u, height);

    D3D12_COMMAND_QUEUE_DESC qdesc{};
    qdesc.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    qdesc.Priority = D3D12_COMMAND_QUEUE_PRIORITY_NORMAL;
    if (FAILED(synth->device->CreateCommandQueue(&qdesc, IID_PPV_ARGS(&synth->command_queue)))) {
        dcomp_synth_underlay_destroy(synth);
        return DCOMP_ERR_D3D12;
    }

    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        if (FAILED(synth->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&synth->allocators[i])))) {
            dcomp_synth_underlay_destroy(synth);
            return DCOMP_ERR_D3D12;
        }
    }

    if (FAILED(synth->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, synth->allocators[0].Get(), nullptr, IID_PPV_ARGS(&synth->cmd_list)))) {
        dcomp_synth_underlay_destroy(synth);
        return DCOMP_ERR_D3D12;
    }
    synth->cmd_list->Close();

    D3D12_DESCRIPTOR_HEAP_DESC heap_desc{};
    heap_desc.NumDescriptors = kSwapChainBufferCount;
    heap_desc.Type = D3D12_DESCRIPTOR_HEAP_TYPE_RTV;
    heap_desc.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_NONE;
    if (FAILED(synth->device->CreateDescriptorHeap(&heap_desc, IID_PPV_ARGS(&synth->rtv_heap)))) {
        dcomp_synth_underlay_destroy(synth);
        return DCOMP_ERR_D3D12;
    }
    synth->rtv_descriptor_size = synth->device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_RTV);

    if (FAILED(synth->device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&synth->fence)))) {
        dcomp_synth_underlay_destroy(synth);
        return DCOMP_ERR_D3D12;
    }
    synth->fence_event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!synth->fence_event) {
        dcomp_synth_underlay_destroy(synth);
        return DCOMP_ERR_WIN32;
    }

    DXGI_SWAP_CHAIN_DESC1 sc_desc{};
    sc_desc.Width = synth->width;
    sc_desc.Height = synth->height;
    sc_desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    sc_desc.SampleDesc.Count = 1;
    sc_desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sc_desc.BufferCount = kSwapChainBufferCount;
    sc_desc.Scaling = DXGI_SCALING_STRETCH;
    sc_desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    sc_desc.AlphaMode = DXGI_ALPHA_MODE_PREMULTIPLIED;
    sc_desc.Flags = 0;

    ComPtr<IDXGISwapChain1> sc1;
    if (FAILED(synth->dxgi_factory->CreateSwapChainForComposition(synth->command_queue.Get(), &sc_desc, nullptr, &sc1)) ||
        FAILED(sc1.As(&synth->swap_chain))) {
        dcomp_synth_underlay_destroy(synth);
        return DCOMP_ERR_DXGI;
    }

    if (synth_acquire_buffers_and_rtvs(synth) != DCOMP_OK) {
        dcomp_synth_underlay_destroy(synth);
        return DCOMP_ERR_DXGI;
    }

    *out_synth = synth;
    return DCOMP_OK;
}

// Presents one frame, or none (DCOMP_OK, present count unchanged) while the back buffer's last frame hasn't run: the
// queue then waits for DWM to give a buffer back, which on WARP may not come until the window shows. Never waits.
static DcompResult synth_render_frame_locked(DcompSyntheticUnderlay* synth, float phase_seconds) {
    if (!synth || !synth->swap_chain || !synth->command_queue || !synth->fence || !synth->fence_event) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (!std::isfinite(phase_seconds)) {
        phase_seconds = 0.0f;
    }
    synth->last_phase_seconds = phase_seconds;

    const DcompResult resized = synth_apply_pending_resize(synth, 0);
    if (resized != DCOMP_OK) return resized;
    // No new work while a resize waits for the queue to go idle.
    if (synth->pending_width != 0) return DCOMP_OK;

    const uint32_t idx = synth->swap_chain->GetCurrentBackBufferIndex();
    if (idx >= kSwapChainBufferCount || !synth->backbuffers[idx]) {
        return DCOMP_ERR_D3D12;
    }

    const uint64_t completed = synth->fence->GetCompletedValue();
    if (completed == UINT64_MAX) {
        return DCOMP_ERR_DEVICE_LOST;
    }
    if (completed < synth->backbuffer_fence_values[idx]) {
        return DCOMP_OK;
    }

    auto* alloc = synth->allocators[idx].Get();
    HRESULT hr = alloc->Reset();
    if (FAILED(hr)) return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;
    hr = synth->cmd_list->Reset(alloc, nullptr);
    if (FAILED(hr)) return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;

    ID3D12Resource* bb = synth->backbuffers[idx].Get();
    D3D12_RESOURCE_BARRIER to_rt{};
    to_rt.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    to_rt.Transition.pResource = bb;
    to_rt.Transition.StateBefore = D3D12_RESOURCE_STATE_PRESENT;
    to_rt.Transition.StateAfter = D3D12_RESOURCE_STATE_RENDER_TARGET;
    to_rt.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    synth->cmd_list->ResourceBarrier(1, &to_rt);

    D3D12_CPU_DESCRIPTOR_HANDLE rtv = synth->rtv_heap->GetCPUDescriptorHandleForHeapStart();
    rtv.ptr += static_cast<SIZE_T>(idx) * synth->rtv_descriptor_size;

    const float bg_r = 0.06f + 0.05f * std::sin(phase_seconds * 0.9f);
    const float bg_g = 0.14f + 0.08f * std::sin(phase_seconds * 1.3f + 1.1f);
    const float bg_b = 0.24f + 0.10f * std::cos(phase_seconds * 0.7f);
    const float bg_color[4] = { bg_r, bg_g, bg_b, 1.0f };
    synth->cmd_list->ClearRenderTargetView(rtv, bg_color, 0, nullptr);

    const LONG W = static_cast<LONG>(synth->width);
    const LONG H = static_cast<LONG>(synth->height);

    auto clear_rect = [&](LONG l, LONG t, LONG r, LONG b, float cr, float cg, float cb) {
        l = std::clamp<LONG>(l, 0, W);
        t = std::clamp<LONG>(t, 0, H);
        r = std::clamp<LONG>(r, 0, W);
        b = std::clamp<LONG>(b, 0, H);
        if (r > l && b > t) {
            D3D12_RECT rect{l, t, r, b};
            const float c[4] = {cr, cg, cb, 1.0f};
            synth->cmd_list->ClearRenderTargetView(rtv, c, 1, &rect);
        }
    };

    const float u = 0.5f + 0.42f * std::sin(phase_seconds * 2.1f);
    const float v = 0.5f + 0.38f * std::cos(phase_seconds * 1.6f);
    const LONG bar_w = std::max<LONG>(16, W / 8);
    const LONG bar_x = static_cast<LONG>(u * static_cast<float>(std::max<LONG>(1, W - bar_w)));
    clear_rect(bar_x, 0, bar_x + bar_w, H, 0.05f, 0.62f, 0.78f);

    const LONG hbar_h = std::max<LONG>(12, H / 10);
    const LONG hbar_y = static_cast<LONG>(v * static_cast<float>(std::max<LONG>(1, H - hbar_h)));
    clear_rect(0, hbar_y, W, hbar_y + hbar_h, 0.92f, 0.42f, 0.18f);

    const LONG box_sz = std::max<LONG>(24, std::min(W, H) / 5);
    const LONG bx = static_cast<LONG>((0.5f + 0.35f * std::cos(phase_seconds * 2.7f)) * static_cast<float>(std::max<LONG>(1, W - box_sz)));
    const LONG by = static_cast<LONG>((0.5f + 0.35f * std::sin(phase_seconds * 2.3f)) * static_cast<float>(std::max<LONG>(1, H - box_sz)));
    clear_rect(bx, by, bx + box_sz, by + box_sz, 0.88f, 0.22f, 0.52f);

    const LONG bw = std::min<LONG>(4, std::min(W, H));
    clear_rect(0, 0, W, bw, 0.18f, 0.92f, 0.45f);
    clear_rect(0, H - bw, W, H, 0.18f, 0.92f, 0.45f);
    clear_rect(0, 0, bw, H, 0.18f, 0.92f, 0.45f);
    clear_rect(W - bw, 0, W, H, 0.18f, 0.92f, 0.45f);

    D3D12_RESOURCE_BARRIER to_present{};
    to_present.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    to_present.Transition.pResource = bb;
    to_present.Transition.StateBefore = D3D12_RESOURCE_STATE_RENDER_TARGET;
    to_present.Transition.StateAfter = D3D12_RESOURCE_STATE_PRESENT;
    to_present.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    synth->cmd_list->ResourceBarrier(1, &to_present);

    hr = synth->cmd_list->Close();
    if (FAILED(hr)) {
        return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;
    }

    ID3D12CommandList* lists[] = { synth->cmd_list.Get() };
    synth->command_queue->ExecuteCommandLists(1, lists);

    HRESULT present_hr = synth->swap_chain->Present(0, 0);

    // Always signal fence after ExecuteCommandLists and verify HRESULT so we never store an unsignaled fence value
    const uint64_t signal_val = ++synth->fence_value;
    HRESULT sig_hr = synth->command_queue->Signal(synth->fence.Get(), signal_val);
    if (SUCCEEDED(sig_hr)) {
        synth->backbuffer_fence_values[idx] = signal_val;
    }

    if (FAILED(present_hr)) {
        return dcomp_is_device_lost_hr(present_hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DXGI;
    }
    if (FAILED(sig_hr)) {
        return dcomp_is_device_lost_hr(sig_hr) ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_D3D12;
    }

    synth->present_count.fetch_add(1, std::memory_order_relaxed);
    return DCOMP_OK;
}

DCOMP_API void dcomp_synth_underlay_destroy(DcompSyntheticUnderlay* synth) {
    if (!synth) return;
    {
        std::lock_guard<std::mutex> lock(synth->mutex);
        synth_drain_gpu(synth);
        for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
            synth->backbuffers[i].Reset();
        }
        synth->swap_chain.Reset();
        synth->rtv_heap.Reset();
        synth->cmd_list.Reset();
        for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
            synth->allocators[i].Reset();
        }
        synth->fence.Reset();
        if (synth->fence_event) {
            CloseHandle(synth->fence_event);
            synth->fence_event = nullptr;
        }
        synth->command_queue.Reset();
        synth->dxgi_factory.Reset();
        synth->device.Reset();
    }
    delete synth;
}

DCOMP_API uint64_t dcomp_synth_underlay_get_swapchain(DcompSyntheticUnderlay* synth) {
    if (!synth) return 0;
    std::lock_guard<std::mutex> lock(synth->mutex);
    if (!synth->swap_chain) return 0;
    return ptr_to_u64(synth->swap_chain.Get());
}

DCOMP_API DcompResult dcomp_synth_underlay_resize(DcompSyntheticUnderlay* synth, uint32_t width, uint32_t height) {
    if (!synth) return DCOMP_ERR_INVALID_ARG;
    std::lock_guard<std::mutex> lock(synth->mutex);
    if (!synth->swap_chain) return DCOMP_ERR_INVALID_ARG;
    const uint32_t w = std::max<uint32_t>(1u, width);
    const uint32_t h = std::max<uint32_t>(1u, height);
    if (w == synth->width && h == synth->height) {
        synth->pending_width = 0;
        synth->pending_height = 0;
        return DCOMP_OK;
    }
    synth->pending_width = w;
    synth->pending_height = h;
    const DcompResult resized = synth_apply_pending_resize(synth, kSynthResizeIdleWaitMs);
    if (resized != DCOMP_OK || synth->pending_width != 0) return resized;
    return synth_render_frame_locked(synth, synth->last_phase_seconds);
}

DCOMP_API DcompResult dcomp_synth_underlay_render_frame(DcompSyntheticUnderlay* synth, float phase_seconds) {
    if (!synth) return DCOMP_ERR_INVALID_ARG;
    std::lock_guard<std::mutex> lock(synth->mutex);
    return synth_render_frame_locked(synth, phase_seconds);
}

DCOMP_API uint64_t dcomp_synth_underlay_get_present_count(DcompSyntheticUnderlay* synth) {
    if (!synth) return 0;
    return synth->present_count.load(std::memory_order_relaxed);
}

DCOMP_API DcompResult dcomp_capture_hwnd_client_bgra(
    uint64_t hwnd_val,
    uint8_t* out_bgra,
    uint32_t buf_bytes,
    uint32_t* out_width,
    uint32_t* out_height
) {
    HWND hwnd = u64_to_ptr<HWND__>(hwnd_val);
    if (!hwnd || !IsWindow(hwnd) || !out_width || !out_height) {
        return DCOMP_ERR_INVALID_ARG;
    }

    RECT rc{};
    if (!GetClientRect(hwnd, &rc)) {
        return DCOMP_ERR_WIN32;
    }
    const int w = rc.right - rc.left;
    const int h = rc.bottom - rc.top;
    if (w <= 0 || h <= 0) {
        *out_width = 0;
        *out_height = 0;
        return DCOMP_ERR_INVALID_ARG;
    }

    *out_width = static_cast<uint32_t>(w);
    *out_height = static_cast<uint32_t>(h);
    const uint64_t needed = static_cast<uint64_t>(w) * static_cast<uint64_t>(h) * 4ull;
    if (!out_bgra || static_cast<uint64_t>(buf_bytes) < needed) {
        return DCOMP_ERR_BUFFER_TOO_SMALL;
    }

    POINT tl{0, 0};
    ClientToScreen(hwnd, &tl);

    HDC screen_dc = GetDC(nullptr);
    if (!screen_dc) return DCOMP_ERR_WIN32;

    HDC mem_dc = CreateCompatibleDC(screen_dc);
    if (!mem_dc) {
        ReleaseDC(nullptr, screen_dc);
        return DCOMP_ERR_WIN32;
    }

    BITMAPINFO bmi{};
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = w;
    bmi.bmiHeader.biHeight = -h; // top-down DIB
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;

    void* bits = nullptr;
    HBITMAP dib = CreateDIBSection(screen_dc, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
    if (!dib || !bits) {
        if (dib) DeleteObject(dib);
        DeleteDC(mem_dc);
        ReleaseDC(nullptr, screen_dc);
        return DCOMP_ERR_WIN32;
    }

    HGDIOBJ old_obj = SelectObject(mem_dc, dib);
    const BOOL ok = BitBlt(mem_dc, 0, 0, w, h, screen_dc, tl.x, tl.y, SRCCOPY | CAPTUREBLT);
    if (ok) {
        std::memcpy(out_bgra, bits, static_cast<size_t>(needed));
    }

    SelectObject(mem_dc, old_obj);
    DeleteObject(dib);
    DeleteDC(mem_dc);
    ReleaseDC(nullptr, screen_dc);
    return ok ? DCOMP_OK : DCOMP_ERR_WIN32;
}

} // extern "C"
