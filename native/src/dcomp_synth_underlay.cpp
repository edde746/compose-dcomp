#include "dcomp_host_internal.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <new>

#ifdef DCOMP_SYNTH_TEST_HOOKS
DcompSynthTestHooks g_synth_test_hooks;
#endif

namespace {

// Surfaces whose thread hasn't released their objects yet (live or destroyed), and those destroyed among them.
std::mutex g_unreleased_mutex;
std::condition_variable g_unreleased_cv;
uint32_t g_unreleased = 0;
uint32_t g_retaining = 0;

// How long resize waits for the surface's thread to apply the new size before leaving it to that thread.
constexpr auto kResizeWait = std::chrono::milliseconds(100);
// How often the thread polls the queue while it can't register for its completion, and retries a failed Signal.
constexpr DWORD kPollMs = 10;
constexpr DWORD kSignalRetryMs = 100;
// How often a destroyed surface whose queue hasn't run checks whether its device was removed.
constexpr DWORD kRetireCheckMs = 1000;
// How often a frame waiting for its window to show checks it.
constexpr DWORD kHiddenPollMs = 16;

DcompResult hr_result(HRESULT hr, DcompResult otherwise) {
    return dcomp_is_device_lost_hr(hr) ? DCOMP_ERR_DEVICE_LOST : otherwise;
}

HRESULT queue_signal(DcompSyntheticUnderlay* s, uint64_t value) {
#ifdef DCOMP_SYNTH_TEST_HOOKS
    if (const auto hook = g_synth_test_hooks.signal.load()) return hook(s->command_queue.Get(), s->fence.Get(), value);
#endif
    return s->command_queue->Signal(s->fence.Get(), value);
}

HRESULT swap_chain_present(DcompSyntheticUnderlay* s) {
#ifdef DCOMP_SYNTH_TEST_HOOKS
    if (const auto hook = g_synth_test_hooks.present.load()) return hook(s->swap_chain.Get());
#endif
    return s->swap_chain->Present(0, 0);
}

HRESULT swap_chain_resize(DcompSyntheticUnderlay* s, uint32_t w, uint32_t h) {
#ifdef DCOMP_SYNTH_TEST_HOOKS
    if (const auto hook = g_synth_test_hooks.resize.load()) return hook(s->swap_chain.Get(), w, h);
#endif
    return s->swap_chain->ResizeBuffers(kSwapChainBufferCount, w, h, DXGI_FORMAT_B8G8R8A8_UNORM, 0);
}

// Arranges for fence_event to fire by target, keeping at most one registration outstanding (each stays with the fence
// until it completes). False: the caller polls instead (an earlier target than the outstanding one, or registration
// failed).
bool arm_fence_event(DcompSyntheticUnderlay* s, uint64_t target) {
    if (s->armed != 0 && s->fence->GetCompletedValue() < s->armed) {
        // Fires at s->armed: by target, or before it (the caller then arms again).
        return target >= s->armed;
    }
    if (FAILED(s->fence->SetEventOnCompletion(target, s->fence_event))) {
        s->armed = 0;
        return false;
    }
    s->armed = target;
    return true;
}

// Under s->mutex: the thread starts a step that calls DXGI, unless the surface was destroyed.
bool begin_step(DcompSyntheticUnderlay* s) {
    if (s->closed) return false;
    s->working = true;
    return true;
}

// Under s->mutex: the step ended; what's in flight now.
void end_step(DcompSyntheticUnderlay* s) {
    s->working = false;
    s->submitted = s->fence_value;
    s->untracked_work = s->untracked;
}

// Whether frames wait: WARP, and the window isn't shown, or is minimized (DWM takes no buffer then).
bool window_hides_frames(const DcompSyntheticUnderlay* s) {
    return s->hold_until_visible && (!IsWindowVisible(s->hold_until_visible) || IsIconic(s->hold_until_visible));
}

// Under g_unreleased_mutex: count s among the retained surfaces.
void count_retained(DcompSyntheticUnderlay* s) {
    if (s->counted) return;
    s->counted = true;
    ++g_retaining;
}

DcompResult acquire_buffers(DcompSyntheticUnderlay* s) {
    D3D12_CPU_DESCRIPTOR_HANDLE rtv = s->rtv_heap->GetCPUDescriptorHandleForHeapStart();
    for (uint32_t i = 0; i < kSwapChainBufferCount; ++i) {
        const HRESULT hr = s->swap_chain->GetBuffer(i, IID_PPV_ARGS(&s->backbuffers[i]));
        if (FAILED(hr)) {
            for (auto& b : s->backbuffers) b.Reset();
            return hr_result(hr, DCOMP_ERR_DXGI);
        }
        s->device->CreateRenderTargetView(s->backbuffers[i].Get(), nullptr, rtv);
        rtv.ptr += s->rtv_descriptor_size;
    }
    return DCOMP_OK;
}

void release_objects(DcompSyntheticUnderlay* s) {
    for (auto& b : s->backbuffers) b.Reset();
    s->swap_chain.Reset();
    s->rtv_heap.Reset();
    s->cmd_list.Reset();
    for (auto& a : s->allocators) a.Reset();
    s->fence.Reset();
    s->command_queue.Reset();
    s->device.Reset();
    if (s->fence_event) CloseHandle(s->fence_event);
    if (s->wake_event) CloseHandle(s->wake_event);
    s->fence_event = nullptr;
    s->wake_event = nullptr;
}

// Work whose Signal failed has no fence value until a later Signal covers it (the queue runs in order); until then
// none of its allocators or buffers is reused. DCOMP_OK once covered, DCOMP_ERR_DEVICE_LOST, or DCOMP_ERR_D3D12 while
// the queue still refuses the Signal.
DcompResult cover_untracked(DcompSyntheticUnderlay* s) {
    if (!s->untracked) return DCOMP_OK;
    const HRESULT hr = queue_signal(s, s->fence_value + 1);
    if (FAILED(hr)) return hr_result(hr, DCOMP_ERR_D3D12);
    ++s->fence_value;
    for (auto& v : s->backbuffer_fence_values) v = s->fence_value;
    s->untracked = false;
    return DCOMP_OK;
}

// Resizes the buffers, the queue idle. *usable: the swap chain has buffers (the new ones, or after a failure the old
// ones again); otherwise the surface has failed.
DcompResult resize_buffers(DcompSyntheticUnderlay* s, uint32_t w, uint32_t h, bool* usable) {
    for (auto& b : s->backbuffers) b.Reset();
    const HRESULT hr = swap_chain_resize(s, w, h);
    if (SUCCEEDED(hr)) {
        s->width = w;
        s->height = h;
    }
    const DcompResult acquired = acquire_buffers(s);
    *usable = acquired == DCOMP_OK && !dcomp_is_device_lost_hr(hr);
    if (FAILED(hr)) return hr_result(hr, DCOMP_ERR_DXGI);
    return acquired;
}

// Records a frame into back buffer idx (whose last frame ran), submits it and presents it. Work that reached the queue
// is tracked by a fence value even when Present failed, or marked untracked when its Signal failed.
DcompResult draw_and_present(DcompSyntheticUnderlay* s, uint32_t idx, float phase_seconds) {
    auto* alloc = s->allocators[idx].Get();
    HRESULT hr = alloc->Reset();
    if (FAILED(hr)) return hr_result(hr, DCOMP_ERR_D3D12);
    hr = s->cmd_list->Reset(alloc, nullptr);
    if (FAILED(hr)) return hr_result(hr, DCOMP_ERR_D3D12);

    ID3D12Resource* bb = s->backbuffers[idx].Get();
    D3D12_RESOURCE_BARRIER to_rt{};
    to_rt.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    to_rt.Transition.pResource = bb;
    to_rt.Transition.StateBefore = D3D12_RESOURCE_STATE_PRESENT;
    to_rt.Transition.StateAfter = D3D12_RESOURCE_STATE_RENDER_TARGET;
    to_rt.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    s->cmd_list->ResourceBarrier(1, &to_rt);

    D3D12_CPU_DESCRIPTOR_HANDLE rtv = s->rtv_heap->GetCPUDescriptorHandleForHeapStart();
    rtv.ptr += static_cast<SIZE_T>(idx) * s->rtv_descriptor_size;

    const float bg_r = 0.06f + 0.05f * std::sin(phase_seconds * 0.9f);
    const float bg_g = 0.14f + 0.08f * std::sin(phase_seconds * 1.3f + 1.1f);
    const float bg_b = 0.24f + 0.10f * std::cos(phase_seconds * 0.7f);
    const float bg_color[4] = { bg_r, bg_g, bg_b, 1.0f };
    s->cmd_list->ClearRenderTargetView(rtv, bg_color, 0, nullptr);

    const LONG W = static_cast<LONG>(s->width);
    const LONG H = static_cast<LONG>(s->height);

    auto clear_rect = [&](LONG l, LONG t, LONG r, LONG b, float cr, float cg, float cb) {
        l = std::clamp<LONG>(l, 0, W);
        t = std::clamp<LONG>(t, 0, H);
        r = std::clamp<LONG>(r, 0, W);
        b = std::clamp<LONG>(b, 0, H);
        if (r > l && b > t) {
            D3D12_RECT rect{l, t, r, b};
            const float c[4] = {cr, cg, cb, 1.0f};
            s->cmd_list->ClearRenderTargetView(rtv, c, 1, &rect);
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
    s->cmd_list->ResourceBarrier(1, &to_present);

    hr = s->cmd_list->Close();
    if (FAILED(hr)) return hr_result(hr, DCOMP_ERR_D3D12);

    ID3D12CommandList* lists[] = { s->cmd_list.Get() };
    s->command_queue->ExecuteCommandLists(1, lists);

    const HRESULT present_hr = swap_chain_present(s);
    const HRESULT signal_hr = queue_signal(s, s->fence_value + 1);
    if (SUCCEEDED(signal_hr)) {
        ++s->fence_value;
        s->backbuffer_fence_values[idx] = s->fence_value;
    } else {
        s->untracked = true;
    }
    if (FAILED(present_hr)) return hr_result(present_hr, DCOMP_ERR_DXGI);
    s->present_count.fetch_add(1, std::memory_order_relaxed);
    // An ordinary Signal failure is covered by the next step's Signal.
    return FAILED(signal_hr) ? hr_result(signal_hr, DCOMP_OK) : DCOMP_OK;
}

// Under s->mutex: an error the thread hit, for the callers.
void record_error(DcompSyntheticUnderlay* s, DcompResult r, bool usable) {
    if (r == DCOMP_OK) return;
    if (!usable || r == DCOMP_ERR_DEVICE_LOST) {
        if (s->failed == DCOMP_OK) s->failed = r;
    } else {
        s->reported = r;
    }
}

// Under s->mutex: what a call returns before its own work (once for an error no call saw yet).
DcompResult take_error(DcompSyntheticUnderlay* s) {
    if (s->failed != DCOMP_OK) return s->failed;
    const DcompResult r = s->reported;
    s->reported = DCOMP_OK;
    return r;
}

// Once destroyed: releases the objects after the queue ran everything submitted, or once the device is lost.
void retire(DcompSyntheticUnderlay* s) {
    // Counted at destroy when it had work in flight; otherwise here, if the queue turns out not to have run.
    auto count_retaining = [s] {
        std::lock_guard<std::mutex> lock(g_unreleased_mutex);
        count_retained(s);
    };
    for (;;) {
        if (s->device->GetDeviceRemovedReason() != S_OK) break;
        const DcompResult covered = cover_untracked(s);
        if (covered == DCOMP_ERR_DEVICE_LOST) break;
        if (covered != DCOMP_OK) {
            count_retaining();
            Sleep(kSignalRetryMs);
            continue;
        }
        if (s->fence->GetCompletedValue() >= s->fence_value) break;  // UINT64_MAX: lost
        count_retaining();
        if (arm_fence_event(s, s->fence_value)) {
            WaitForSingleObject(s->fence_event, kRetireCheckMs);
        } else {
            Sleep(kPollMs);
        }
    }
    release_objects(s);
    {
        std::lock_guard<std::mutex> lock(g_unreleased_mutex);
        --g_unreleased;
        if (s->counted) --g_retaining;
    }
    delete s;
    g_unreleased_cv.notify_all();
}

// The surface's thread. It holds a reference to this library, released as it exits, so a caller unloading the
// library (after destroy) doesn't unload code the thread still runs.
DWORD WINAPI run(void* param) {
    auto* s = static_cast<DcompSyntheticUnderlay*>(param);
    const HMODULE module = s->module;
    SetThreadDescription(GetCurrentThread(), L"dcomp synthetic underlay");
    for (;;) {
        bool frame = false;
        uint32_t want_w = 0;
        uint32_t want_h = 0;
        uint64_t resize_seq = 0;
        {
            std::lock_guard<std::mutex> lock(s->mutex);
            if (s->closed) break;
            if (s->failed == DCOMP_OK) {
                frame = s->frame_requested;
                want_w = s->want_width;
                want_h = s->want_height;
                resize_seq = s->resize_requested;
                // A resize back to the buffers' size.
                if (want_w == s->have_width && want_h == s->have_height && s->resize_done < resize_seq) {
                    s->resize_done = resize_seq;
                    s->resize_result = DCOMP_OK;
                    s->resized_cv.notify_all();
                }
            }
        }

        uint64_t wait_for = 0;
        DWORD timeout = INFINITE;
        if (want_w != 0) {
            const DcompResult covered = cover_untracked(s);
            const uint64_t completed = s->fence->GetCompletedValue();
            if (covered == DCOMP_ERR_DEVICE_LOST || completed == UINT64_MAX) {
                {
                    std::lock_guard<std::mutex> lock(s->mutex);
                    record_error(s, DCOMP_ERR_DEVICE_LOST, false);
                }
                s->resized_cv.notify_all();
                continue;
            }
            if (covered != DCOMP_OK) {
                timeout = kSignalRetryMs;
            } else if (want_w != s->width || want_h != s->height) {
                if (completed < s->fence_value) {
                    wait_for = s->fence_value;
                } else {
                    {
                        std::lock_guard<std::mutex> lock(s->mutex);
                        if (!begin_step(s)) continue;
                    }
                    bool usable = false;
                    const DcompResult r = resize_buffers(s, want_w, want_h, &usable);
                    {
                        std::lock_guard<std::mutex> lock(s->mutex);
                        end_step(s);
                        s->have_width = s->width;
                        s->have_height = s->height;
                        if (r != DCOMP_OK && usable && s->resize_requested == resize_seq) {
                            // Keep the old size: a resize back to it is a no-op, another size tries again. A newer
                            // request is kept: the next step applies it.
                            s->want_width = s->width;
                            s->want_height = s->height;
                        }
                        s->resize_done = std::max(s->resize_done, resize_seq);
                        s->resize_result = r;
                        record_error(s, r, usable);
                        // Show the latest frame at the new size.
                        if (r == DCOMP_OK) s->frame_requested = true;
                    }
                    s->resized_cv.notify_all();
                    continue;
                }
            } else if (frame && window_hides_frames(s)) {
                timeout = kHiddenPollMs;
            } else if (frame) {
                const uint32_t idx = s->swap_chain->GetCurrentBackBufferIndex();
                if (idx >= kSwapChainBufferCount) {
                    {
                        std::lock_guard<std::mutex> lock(s->mutex);
                        record_error(s, DCOMP_ERR_D3D12, false);
                    }
                    s->resized_cv.notify_all();
                    continue;
                }
                if (completed < s->backbuffer_fence_values[idx]) {
                    wait_for = s->backbuffer_fence_values[idx];
                } else {
                    float phase = 0.0f;
                    {
                        std::lock_guard<std::mutex> lock(s->mutex);
                        if (!begin_step(s)) continue;
                        phase = s->phase_seconds;
                        s->frame_requested = false;
                    }
                    const DcompResult r = draw_and_present(s, idx, phase);
                    {
                        std::lock_guard<std::mutex> lock(s->mutex);
                        end_step(s);
                        record_error(s, r, true);
                    }
                    if (r != DCOMP_OK) s->resized_cv.notify_all();
                    continue;
                }
            }
        }

        HANDLE handles[2] = { s->wake_event, s->fence_event };
        DWORD count = 1;
        if (wait_for != 0) {
            if (arm_fence_event(s, wait_for)) {
                count = 2;
            } else {
                timeout = kPollMs;
            }
        }
        WaitForMultipleObjects(count, handles, FALSE, timeout);
    }
    retire(s);
    FreeLibraryAndExitThread(module, 0);
}

}  // namespace

bool dcomp_synth_underlays_wait_released(uint32_t timeout_ms) {
    std::unique_lock<std::mutex> lock(g_unreleased_mutex);
    return g_unreleased_cv.wait_for(lock, std::chrono::milliseconds(timeout_ms), [] { return g_unreleased == 0; });
}

extern "C" {

DCOMP_API DcompResult dcomp_synth_underlay_create(DcompWindow* win, uint32_t width, uint32_t height, DcompSyntheticUnderlay** out_synth) {
    if (!win || !out_synth || !win->device || !win->dxgi_factory) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_synth = nullptr;

    {
        std::lock_guard<std::mutex> lock(g_unreleased_mutex);
        if (g_retaining >= kSynthMaxRetaining) return DCOMP_ERR_OUT_OF_MEMORY;
    }
    auto* s = new (std::nothrow) DcompSyntheticUnderlay();
    if (!s) return DCOMP_ERR_OUT_OF_MEMORY;
    auto fail = [s](DcompResult r) {
        release_objects(s);
        delete s;
        return r;
    };

    s->device = win->device;
    if (win->is_warp) s->hold_until_visible = win->hwnd;
    s->width = std::max<uint32_t>(1u, width);
    s->height = std::max<uint32_t>(1u, height);

    D3D12_COMMAND_QUEUE_DESC qdesc{};
    qdesc.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    qdesc.Priority = D3D12_COMMAND_QUEUE_PRIORITY_NORMAL;
    if (FAILED(s->device->CreateCommandQueue(&qdesc, IID_PPV_ARGS(&s->command_queue)))) return fail(DCOMP_ERR_D3D12);

    for (auto& a : s->allocators) {
        if (FAILED(s->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&a)))) {
            return fail(DCOMP_ERR_D3D12);
        }
    }
    if (FAILED(s->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, s->allocators[0].Get(), nullptr, IID_PPV_ARGS(&s->cmd_list)))) {
        return fail(DCOMP_ERR_D3D12);
    }
    s->cmd_list->Close();

    D3D12_DESCRIPTOR_HEAP_DESC heap_desc{};
    heap_desc.NumDescriptors = kSwapChainBufferCount;
    heap_desc.Type = D3D12_DESCRIPTOR_HEAP_TYPE_RTV;
    heap_desc.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_NONE;
    if (FAILED(s->device->CreateDescriptorHeap(&heap_desc, IID_PPV_ARGS(&s->rtv_heap)))) return fail(DCOMP_ERR_D3D12);
    s->rtv_descriptor_size = s->device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_RTV);

    if (FAILED(s->device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&s->fence)))) return fail(DCOMP_ERR_D3D12);
    s->fence_event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    s->wake_event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!s->fence_event || !s->wake_event) return fail(DCOMP_ERR_WIN32);

    DXGI_SWAP_CHAIN_DESC1 sc_desc{};
    sc_desc.Width = s->width;
    sc_desc.Height = s->height;
    sc_desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    sc_desc.SampleDesc.Count = 1;
    sc_desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sc_desc.BufferCount = kSwapChainBufferCount;
    sc_desc.Scaling = DXGI_SCALING_STRETCH;
    sc_desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    sc_desc.AlphaMode = DXGI_ALPHA_MODE_PREMULTIPLIED;
    sc_desc.Flags = 0;

    ComPtr<IDXGISwapChain1> sc1;
    if (FAILED(win->dxgi_factory->CreateSwapChainForComposition(s->command_queue.Get(), &sc_desc, nullptr, &sc1)) ||
        FAILED(sc1.As(&s->swap_chain))) {
        return fail(DCOMP_ERR_DXGI);
    }
    if (acquire_buffers(s) != DCOMP_OK) return fail(DCOMP_ERR_DXGI);

    s->want_width = s->have_width = s->width;
    s->want_height = s->have_height = s->height;
    if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS, reinterpret_cast<LPCWSTR>(&run), &s->module)) {
        return fail(DCOMP_ERR_WIN32);
    }
    {
        std::lock_guard<std::mutex> lock(g_unreleased_mutex);
        ++g_unreleased;
    }
    const HANDLE thread = CreateThread(nullptr, 0, run, s, 0, nullptr);
    if (!thread) {
        {
            std::lock_guard<std::mutex> lock(g_unreleased_mutex);
            --g_unreleased;
        }
        FreeLibrary(s->module);
        return fail(DCOMP_ERR_WIN32);
    }
    CloseHandle(thread);
    *out_synth = s;
    return DCOMP_OK;
}

DCOMP_API void dcomp_synth_underlay_destroy(DcompSyntheticUnderlay* synth) {
    if (!synth) return;
    std::lock_guard<std::mutex> lock(synth->mutex);
    // Counted now if it has work in flight: in a DXGI call (which may not return soon), or submitted and not yet run.
    if (synth->working || synth->untracked_work || synth->fence->GetCompletedValue() < synth->submitted) {
        std::lock_guard<std::mutex> retained(g_unreleased_mutex);
        count_retained(synth);
    }
    synth->closed = true;
    SetEvent(synth->wake_event);
}

DCOMP_API uint64_t dcomp_synth_underlay_get_swapchain(DcompSyntheticUnderlay* synth) {
    if (!synth) return 0;
    std::lock_guard<std::mutex> lock(synth->mutex);
    if (synth->closed || !synth->swap_chain) return 0;
    return ptr_to_u64(synth->swap_chain.Get());
}

DCOMP_API DcompResult dcomp_synth_underlay_resize(DcompSyntheticUnderlay* synth, uint32_t width, uint32_t height) {
    if (!synth) return DCOMP_ERR_INVALID_ARG;
    const uint32_t w = std::max<uint32_t>(1u, width);
    const uint32_t h = std::max<uint32_t>(1u, height);
    std::unique_lock<std::mutex> lock(synth->mutex);
    if (synth->closed) return DCOMP_ERR_INVALID_ARG;
    if (synth->failed != DCOMP_OK) return synth->failed;
    const uint64_t seq = ++synth->resize_requested;
    const bool in_progress = synth->resize_done + 1 < seq;
    synth->want_width = w;
    synth->want_height = h;
    if (!in_progress && w == synth->have_width && h == synth->have_height) {
        synth->resize_done = seq;
        synth->resize_result = DCOMP_OK;
        return take_error(synth);
    }
    SetEvent(synth->wake_event);
    const bool done = synth->resized_cv.wait_for(lock, kResizeWait, [&] {
        return synth->resize_done >= seq || synth->failed != DCOMP_OK;
    });
    if (synth->failed != DCOMP_OK) return synth->failed;
    if (done && synth->resize_result != DCOMP_OK) {
        synth->reported = DCOMP_OK;
        return synth->resize_result;
    }
    return take_error(synth);
}

DCOMP_API DcompResult dcomp_synth_underlay_render_frame(DcompSyntheticUnderlay* synth, float phase_seconds) {
    if (!synth) return DCOMP_ERR_INVALID_ARG;
    std::lock_guard<std::mutex> lock(synth->mutex);
    if (synth->closed) return DCOMP_ERR_INVALID_ARG;
    if (synth->failed != DCOMP_OK) return synth->failed;
    synth->phase_seconds = std::isfinite(phase_seconds) ? phase_seconds : 0.0f;
    synth->frame_requested = true;
    SetEvent(synth->wake_event);
    return take_error(synth);
}

DCOMP_API uint64_t dcomp_synth_underlay_get_present_count(DcompSyntheticUnderlay* synth) {
    if (!synth) return 0;
    return synth->present_count.load(std::memory_order_relaxed);
}

}  // extern "C"
