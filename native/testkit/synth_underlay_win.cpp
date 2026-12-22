#include "synth_underlay_win.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <new>

using Microsoft::WRL::ComPtr;

#ifdef DCOMP_SYNTH_TEST_HOOKS
DcompSynthTestHooks g_synth_test_hooks;
#endif

namespace {

// Destroyed surfaces that still hold their objects because of work in flight.
std::mutex g_retained_mutex;
uint32_t g_retained = 0;

// How long resize waits for the surface's thread to apply the new size and present at it before leaving it to that thread.
constexpr auto kResizeWait = std::chrono::milliseconds(100);
// How long destroy waits for the surface's thread to release everything. Normally that takes a frame at most, and the
// caller needs it: while anything references a removed device, D3D12CreateDevice fails for its adapter.
constexpr DWORD kReleaseWaitMs = 500;
// How often the thread polls the queue while it can't register for its completion, and retries a failed Signal.
constexpr DWORD kPollMs = 10;
constexpr DWORD kSignalRetryMs = 100;
// How often a destroyed surface whose queue hasn't run checks whether its device was removed.
constexpr DWORD kRetireCheckMs = 1000;
// How often a frame waiting for its window to show checks it.
constexpr DWORD kHiddenPollMs = 16;

bool is_device_lost(HRESULT hr) {
    return hr == DXGI_ERROR_DEVICE_REMOVED || hr == DXGI_ERROR_DEVICE_RESET || hr == DXGI_ERROR_DEVICE_HUNG ||
           hr == DXGI_ERROR_DRIVER_INTERNAL_ERROR;
}

int32_t result_of(HRESULT hr) {
    return is_device_lost(hr) ? kSynthDeviceLost : kSynthFailed;
}

HRESULT queue_signal(DcompSynth* s, uint64_t value) {
#ifdef DCOMP_SYNTH_TEST_HOOKS
    if (const auto hook = g_synth_test_hooks.signal.load()) return hook(s->command_queue.Get(), s->fence.Get(), value);
#endif
    return s->command_queue->Signal(s->fence.Get(), value);
}

HRESULT swap_chain_present(DcompSynth* s) {
#ifdef DCOMP_SYNTH_TEST_HOOKS
    if (const auto hook = g_synth_test_hooks.present.load()) return hook(s->swap_chain.Get());
#endif
    return s->swap_chain->Present(0, 0);
}

HRESULT swap_chain_resize(DcompSynth* s, uint32_t w, uint32_t h) {
#ifdef DCOMP_SYNTH_TEST_HOOKS
    if (const auto hook = g_synth_test_hooks.resize.load()) return hook(s->swap_chain.Get(), w, h);
#endif
    return s->swap_chain->ResizeBuffers(kSynthBufferCount, w, h, DXGI_FORMAT_B8G8R8A8_UNORM, 0);
}

// Arranges for fence_event to fire by target, keeping at most one registration outstanding (each stays with the fence
// until it completes). False: the caller polls instead (an earlier target than the outstanding one, or registration
// failed).
bool arm_fence_event(DcompSynth* s, uint64_t target) {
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
bool begin_step(DcompSynth* s) {
    if (s->closed) return false;
    s->working = true;
    return true;
}

// Under s->mutex: the step ended; what's in flight now.
void end_step(DcompSynth* s) {
    s->working = false;
    s->submitted = s->fence_value;
    s->untracked_work = s->untracked;
}

// Whether frames wait: WARP, and the window isn't shown, or is minimized (DWM takes no buffer then).
bool window_hides_frames(const DcompSynth* s) {
    return s->hold_until_visible && (!IsWindowVisible(s->hold_until_visible) || IsIconic(s->hold_until_visible));
}

// Under g_retained_mutex: count s among the retained surfaces.
void count_retained(DcompSynth* s) {
    if (s->counted) return;
    s->counted = true;
    ++g_retained;
}

int32_t acquire_buffers(DcompSynth* s) {
    D3D12_CPU_DESCRIPTOR_HANDLE rtv = s->rtv_heap->GetCPUDescriptorHandleForHeapStart();
    for (uint32_t i = 0; i < kSynthBufferCount; ++i) {
        const HRESULT hr = s->swap_chain->GetBuffer(i, IID_PPV_ARGS(&s->backbuffers[i]));
        if (FAILED(hr)) {
            for (auto& b : s->backbuffers) b.Reset();
            return result_of(hr);
        }
        s->device->CreateRenderTargetView(s->backbuffers[i].Get(), nullptr, rtv);
        rtv.ptr += s->rtv_descriptor_size;
    }
    return kSynthOk;
}

void release_objects(DcompSynth* s) {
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
// none of its allocators or buffers is reused. kSynthOk once covered, kSynthDeviceLost, or kSynthFailed while
// the queue still refuses the Signal.
int32_t cover_untracked(DcompSynth* s) {
    if (!s->untracked) return kSynthOk;
    const HRESULT hr = queue_signal(s, s->fence_value + 1);
    if (FAILED(hr)) return result_of(hr);
    ++s->fence_value;
    for (auto& v : s->backbuffer_fence_values) v = s->fence_value;
    s->untracked = false;
    return kSynthOk;
}

// Resizes the buffers, the queue idle. *usable: the swap chain has buffers (the new ones, or after a failure the old
// ones again); otherwise the surface has failed.
int32_t resize_buffers(DcompSynth* s, uint32_t w, uint32_t h, bool* usable) {
    for (auto& b : s->backbuffers) b.Reset();
    const HRESULT hr = swap_chain_resize(s, w, h);
    if (SUCCEEDED(hr)) {
        s->width = w;
        s->height = h;
    }
    const int32_t acquired = acquire_buffers(s);
    *usable = acquired == kSynthOk && !is_device_lost(hr);
    if (FAILED(hr)) return result_of(hr);
    return acquired;
}

void transition(
    ID3D12GraphicsCommandList* list,
    ID3D12Resource* resource,
    D3D12_RESOURCE_STATES before,
    D3D12_RESOURCE_STATES after
) {
    D3D12_RESOURCE_BARRIER barrier{};
    barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    barrier.Transition.pResource = resource;
    barrier.Transition.StateBefore = before;
    barrier.Transition.StateAfter = after;
    barrier.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    list->ResourceBarrier(1, &barrier);
}

// Moving bars and a box over a pulsing background, framed by the green border the harness looks for.
void record_scene(DcompSynth* s, D3D12_CPU_DESCRIPTOR_HANDLE rtv, float phase) {
    const LONG w = static_cast<LONG>(s->width);
    const LONG h = static_cast<LONG>(s->height);

    const float background[4] = {
        0.06f + 0.05f * std::sin(phase * 0.9f),
        0.14f + 0.08f * std::sin(phase * 1.3f + 1.1f),
        0.24f + 0.10f * std::cos(phase * 0.7f),
        1.0f,
    };
    s->cmd_list->ClearRenderTargetView(rtv, background, 0, nullptr);

    auto fill = [&](LONG l, LONG t, LONG r, LONG b, float red, float green, float blue) {
        const D3D12_RECT rect{std::clamp<LONG>(l, 0, w), std::clamp<LONG>(t, 0, h),
                              std::clamp<LONG>(r, 0, w), std::clamp<LONG>(b, 0, h)};
        if (rect.right > rect.left && rect.bottom > rect.top) {
            const float color[4] = {red, green, blue, 1.0f};
            s->cmd_list->ClearRenderTargetView(rtv, color, 1, &rect);
        }
    };
    auto place = [](float unit, LONG extent, LONG size) {
        return static_cast<LONG>(unit * static_cast<float>(std::max<LONG>(1, extent - size)));
    };

    const LONG bar_w = std::max<LONG>(16, w / 8);
    const LONG bar_x = place(0.5f + 0.42f * std::sin(phase * 2.1f), w, bar_w);
    fill(bar_x, 0, bar_x + bar_w, h, 0.05f, 0.62f, 0.78f);

    const LONG bar_h = std::max<LONG>(12, h / 10);
    const LONG bar_y = place(0.5f + 0.38f * std::cos(phase * 1.6f), h, bar_h);
    fill(0, bar_y, w, bar_y + bar_h, 0.92f, 0.42f, 0.18f);

    const LONG box = std::max<LONG>(24, std::min(w, h) / 5);
    const LONG box_x = place(0.5f + 0.35f * std::cos(phase * 2.7f), w, box);
    const LONG box_y = place(0.5f + 0.35f * std::sin(phase * 2.3f), h, box);
    fill(box_x, box_y, box_x + box, box_y + box, 0.88f, 0.22f, 0.52f);

    constexpr LONG border = 4;
    fill(0, 0, w, border, 0.18f, 0.92f, 0.45f);
    fill(0, h - border, w, h, 0.18f, 0.92f, 0.45f);
    fill(0, 0, border, h, 0.18f, 0.92f, 0.45f);
    fill(w - border, 0, w, h, 0.18f, 0.92f, 0.45f);
}

// Records a frame into back buffer idx (whose last frame ran), submits it and presents it. Work that reached the queue
// is tracked by a fence value even when Present failed, or marked untracked when its Signal failed.
int32_t draw_and_present(DcompSynth* s, uint32_t idx, float phase_seconds) {
    auto* alloc = s->allocators[idx].Get();
    HRESULT hr = alloc->Reset();
    if (FAILED(hr)) return result_of(hr);
    hr = s->cmd_list->Reset(alloc, nullptr);
    if (FAILED(hr)) return result_of(hr);

    ID3D12Resource* bb = s->backbuffers[idx].Get();
    D3D12_CPU_DESCRIPTOR_HANDLE rtv = s->rtv_heap->GetCPUDescriptorHandleForHeapStart();
    rtv.ptr += static_cast<SIZE_T>(idx) * s->rtv_descriptor_size;

    transition(s->cmd_list.Get(), bb, D3D12_RESOURCE_STATE_PRESENT, D3D12_RESOURCE_STATE_RENDER_TARGET);
    record_scene(s, rtv, phase_seconds);
    transition(s->cmd_list.Get(), bb, D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_PRESENT);

    hr = s->cmd_list->Close();
    if (FAILED(hr)) return result_of(hr);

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
    if (FAILED(present_hr)) return result_of(present_hr);
    s->present_count.fetch_add(1, std::memory_order_relaxed);
    // An ordinary Signal failure is covered by the next step's Signal.
    return is_device_lost(signal_hr) ? kSynthDeviceLost : kSynthOk;
}

// Under s->mutex: an error the thread hit, for the callers.
void record_error(DcompSynth* s, int32_t r, bool usable) {
    if (r == kSynthOk) return;
    if (!usable || r == kSynthDeviceLost) {
        if (s->failed == kSynthOk) s->failed = r;
    } else {
        s->reported = r;
    }
}

// Under s->mutex: what a call returns before its own work (once for an error no call saw yet).
int32_t take_error(DcompSynth* s) {
    if (s->failed != kSynthOk) return s->failed;
    const int32_t r = s->reported;
    s->reported = kSynthOk;
    return r;
}

// Once destroyed: releases the objects after the queue ran everything submitted, or once the device is lost.
void retire(DcompSynth* s) {
    // Counted at destroy when it had work in flight; otherwise here, if the queue turns out not to have run.
    auto count_retaining = [s] {
        std::lock_guard<std::mutex> lock(g_retained_mutex);
        count_retained(s);
    };
    for (;;) {
        if (s->device->GetDeviceRemovedReason() != S_OK) break;
        const int32_t covered = cover_untracked(s);
        if (covered == kSynthDeviceLost) break;
        if (covered != kSynthOk) {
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
    if (s->counted) {
        std::lock_guard<std::mutex> lock(g_retained_mutex);
        --g_retained;
    }
    delete s;
}

// The surface's thread. It holds a reference to this library, released as it exits, so a caller unloading the
// library (after destroy) doesn't unload code the thread still runs.
DWORD WINAPI run(void* param) {
    auto* s = static_cast<DcompSynth*>(param);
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
            if (s->failed == kSynthOk) {
                frame = s->frame_requested;
                want_w = s->want_width;
                want_h = s->want_height;
                resize_seq = s->resize_requested;
                // A resize back to the buffers' size.
                if (want_w == s->have_width && want_h == s->have_height && s->resize_done < resize_seq) {
                    s->resize_done = resize_seq;
                    s->resize_shown = resize_seq;
                    s->resize_result = kSynthOk;
                    s->resized_cv.notify_all();
                }
            }
        }

        uint64_t wait_for = 0;
        DWORD timeout = INFINITE;
        if (want_w != 0) {
            const int32_t covered = cover_untracked(s);
            const uint64_t completed = s->fence->GetCompletedValue();
            if (covered == kSynthDeviceLost || completed == UINT64_MAX) {
                {
                    std::lock_guard<std::mutex> lock(s->mutex);
                    record_error(s, kSynthDeviceLost, false);
                }
                s->resized_cv.notify_all();
                continue;
            }
            if (covered != kSynthOk) {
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
                    const int32_t r = resize_buffers(s, want_w, want_h, &usable);
                    {
                        std::lock_guard<std::mutex> lock(s->mutex);
                        end_step(s);
                        s->have_width = s->width;
                        s->have_height = s->height;
                        if (r != kSynthOk && usable && s->resize_requested == resize_seq) {
                            // Keep the old size: a resize back to it is a no-op, another size tries again. A newer
                            // request is kept: the next step applies it.
                            s->want_width = s->width;
                            s->want_height = s->height;
                        }
                        s->resize_done = std::max(s->resize_done, resize_seq);
                        s->resize_result = r;
                        record_error(s, r, usable);
                        // Show the latest frame at the new size.
                        if (r == kSynthOk) s->frame_requested = true;
                    }
                    s->resized_cv.notify_all();
                    continue;
                }
            } else if (frame && window_hides_frames(s)) {
                timeout = kHiddenPollMs;
            } else if (frame) {
                const uint32_t idx = s->swap_chain->GetCurrentBackBufferIndex();
                if (idx >= kSynthBufferCount) {
                    {
                        std::lock_guard<std::mutex> lock(s->mutex);
                        record_error(s, kSynthFailed, false);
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
                    const int32_t r = draw_and_present(s, idx, phase);
                    {
                        std::lock_guard<std::mutex> lock(s->mutex);
                        end_step(s);
                        s->resize_shown = s->resize_done;
                        record_error(s, r, true);
                    }
                    s->resized_cv.notify_all();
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

// The window whose showing the frames wait for: hwnd when the device is WARP's, else none.
HRESULT find_hold_window(IDXGIFactory4* factory, ID3D12Device* device, HWND hwnd, HWND* out) {
    ComPtr<IDXGIAdapter1> warp;
    DXGI_ADAPTER_DESC1 desc{};
    HRESULT hr = factory->EnumWarpAdapter(IID_PPV_ARGS(&warp));
    if (SUCCEEDED(hr)) hr = warp->GetDesc1(&desc);
    if (FAILED(hr)) return hr;
    const LUID luid = device->GetAdapterLuid();
    const bool is_warp = luid.LowPart == desc.AdapterLuid.LowPart && luid.HighPart == desc.AdapterLuid.HighPart;
    *out = is_warp ? hwnd : nullptr;
    return S_OK;
}

}  // namespace

extern "C" {

DCOMP_TESTKIT_API int32_t dcomp_synth_create(
    uint64_t hwnd, uint64_t device, uint32_t width, uint32_t height, DcompSynth** out
) {
    if (!out) return kSynthFailed;
    *out = nullptr;
    if (device == 0) return kSynthFailed;

    {
        std::lock_guard<std::mutex> lock(g_retained_mutex);
        if (g_retained >= kSynthMaxRetained) return kSynthTooManyRetained;
    }
    auto* s = new (std::nothrow) DcompSynth();
    if (!s) return kSynthFailed;
    auto fail = [s](int32_t r) {
        if (FAILED(s->device->GetDeviceRemovedReason())) r = kSynthDeviceLost;
        release_objects(s);
        delete s;
        return r;
    };

    s->device = reinterpret_cast<ID3D12Device*>(static_cast<uintptr_t>(device));
    s->width = std::max<uint32_t>(1u, width);
    s->height = std::max<uint32_t>(1u, height);

    D3D12_COMMAND_QUEUE_DESC qdesc{};
    qdesc.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    qdesc.Priority = D3D12_COMMAND_QUEUE_PRIORITY_NORMAL;
    if (FAILED(s->device->CreateCommandQueue(&qdesc, IID_PPV_ARGS(&s->command_queue)))) return fail(kSynthFailed);

    for (auto& a : s->allocators) {
        if (FAILED(s->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&a)))) {
            return fail(kSynthFailed);
        }
    }
    if (FAILED(s->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, s->allocators[0].Get(), nullptr, IID_PPV_ARGS(&s->cmd_list)))) {
        return fail(kSynthFailed);
    }
    s->cmd_list->Close();

    D3D12_DESCRIPTOR_HEAP_DESC heap_desc{};
    heap_desc.NumDescriptors = kSynthBufferCount;
    heap_desc.Type = D3D12_DESCRIPTOR_HEAP_TYPE_RTV;
    heap_desc.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_NONE;
    if (FAILED(s->device->CreateDescriptorHeap(&heap_desc, IID_PPV_ARGS(&s->rtv_heap)))) return fail(kSynthFailed);
    s->rtv_descriptor_size = s->device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_RTV);

    if (FAILED(s->device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&s->fence)))) return fail(kSynthFailed);
    s->fence_event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    s->wake_event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!s->fence_event || !s->wake_event) return fail(kSynthFailed);

    DXGI_SWAP_CHAIN_DESC1 sc_desc{};
    sc_desc.Width = s->width;
    sc_desc.Height = s->height;
    sc_desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    sc_desc.SampleDesc.Count = 1;
    sc_desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sc_desc.BufferCount = kSynthBufferCount;
    sc_desc.Scaling = DXGI_SCALING_STRETCH;
    sc_desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    sc_desc.AlphaMode = DXGI_ALPHA_MODE_PREMULTIPLIED;
    sc_desc.Flags = 0;

    ComPtr<IDXGIFactory4> factory;
    if (FAILED(CreateDXGIFactory2(0, IID_PPV_ARGS(&factory))) ||
        FAILED(find_hold_window(factory.Get(), s->device.Get(),
                                reinterpret_cast<HWND>(static_cast<uintptr_t>(hwnd)), &s->hold_until_visible))) {
        return fail(kSynthFailed);
    }
    ComPtr<IDXGISwapChain1> sc1;
    if (FAILED(factory->CreateSwapChainForComposition(s->command_queue.Get(), &sc_desc, nullptr, &sc1)) ||
        FAILED(sc1.As(&s->swap_chain))) {
        return fail(kSynthFailed);
    }
    if (acquire_buffers(s) != kSynthOk) return fail(kSynthFailed);

    s->want_width = s->have_width = s->width;
    s->want_height = s->have_height = s->height;
    if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS, reinterpret_cast<LPCWSTR>(&run), &s->module)) {
        return fail(kSynthFailed);
    }
    s->thread = CreateThread(nullptr, 0, run, s, 0, nullptr);
    if (!s->thread) {
        FreeLibrary(s->module);
        return fail(kSynthFailed);
    }
    *out = s;
    return kSynthOk;
}

DCOMP_TESTKIT_API void dcomp_synth_destroy(DcompSynth* synth) {
    if (!synth) return;
    HANDLE thread = nullptr;
    bool stuck = false;
    {
        std::lock_guard<std::mutex> lock(synth->mutex);
        // Counted now if it has work in flight: in a DXGI call (which may not return soon), or submitted and not yet run.
        if (synth->working || synth->untracked_work || synth->fence->GetCompletedValue() < synth->submitted) {
            std::lock_guard<std::mutex> retained(g_retained_mutex);
            count_retained(synth);
            stuck = window_hides_frames(synth);
        }
        thread = synth->thread;
        synth->closed = true;
        SetEvent(synth->wake_event);
    }
    // The surface may be gone from here on.
    if (!stuck) WaitForSingleObject(thread, kReleaseWaitMs);
    CloseHandle(thread);
}

DCOMP_TESTKIT_API uint64_t dcomp_synth_get_swapchain(DcompSynth* synth) {
    if (!synth) return 0;
    std::lock_guard<std::mutex> lock(synth->mutex);
    if (synth->closed || !synth->swap_chain) return 0;
    return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(synth->swap_chain.Get()));
}

DCOMP_TESTKIT_API int32_t dcomp_synth_resize(DcompSynth* synth, uint32_t width, uint32_t height) {
    if (!synth) return kSynthFailed;
    const uint32_t w = std::max<uint32_t>(1u, width);
    const uint32_t h = std::max<uint32_t>(1u, height);
    std::unique_lock<std::mutex> lock(synth->mutex);
    if (synth->closed) return kSynthFailed;
    if (synth->failed != kSynthOk) return synth->failed;
    const uint64_t seq = ++synth->resize_requested;
    const bool in_progress = synth->resize_done + 1 < seq;
    synth->want_width = w;
    synth->want_height = h;
    if (!in_progress && w == synth->have_width && h == synth->have_height) {
        synth->resize_done = seq;
        synth->resize_shown = seq;
        synth->resize_result = kSynthOk;
        return take_error(synth);
    }
    SetEvent(synth->wake_event);
    // Waiting for the frame too lets the new content land in the same compositor frame as the caller's plane geometry.
    synth->resized_cv.wait_for(lock, kResizeWait, [&] {
        if (synth->failed != kSynthOk) return true;
        if (synth->resize_done < seq) return false;
        return synth->resize_result != kSynthOk || synth->resize_shown >= seq || window_hides_frames(synth);
    });
    if (synth->failed != kSynthOk) return synth->failed;
    if (synth->resize_done >= seq && synth->resize_result != kSynthOk) {
        synth->reported = kSynthOk;
        return synth->resize_result;
    }
    return take_error(synth);
}

DCOMP_TESTKIT_API int32_t dcomp_synth_render_frame(DcompSynth* synth, float phase_seconds) {
    if (!synth) return kSynthFailed;
    std::lock_guard<std::mutex> lock(synth->mutex);
    if (synth->closed) return kSynthFailed;
    if (synth->failed != kSynthOk) return synth->failed;
    synth->phase_seconds = std::isfinite(phase_seconds) ? phase_seconds : 0.0f;
    synth->frame_requested = true;
    SetEvent(synth->wake_event);
    return take_error(synth);
}

DCOMP_TESTKIT_API uint64_t dcomp_synth_get_present_count(DcompSynth* synth) {
    if (!synth) return 0;
    return synth->present_count.load(std::memory_order_relaxed);
}

}  // extern "C"
