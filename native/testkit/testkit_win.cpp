#include "dcomp_testkit.h"

#include <windows.h>
#include <d3d12.h>
#include <dxgi1_4.h>
#include <wrl/client.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>

using Microsoft::WRL::ComPtr;

namespace {

constexpr int32_t kOk = 0;
constexpr int32_t kFailed = 1;
constexpr int32_t kDeviceLost = 2;
constexpr uint32_t kBufferCount = 3;

struct HandleCloser {
    void operator()(HANDLE handle) const noexcept { CloseHandle(handle); }
};

} // namespace

// Not thread-safe: the caller serializes every call on one synth, including destroy.
struct DcompSynth {
    ComPtr<ID3D12Device> device;
    ComPtr<ID3D12CommandQueue> queue;
    ComPtr<ID3D12DescriptorHeap> rtv_heap;
    UINT rtv_stride{0};
    std::unique_ptr<void, HandleCloser> fence_event;
    ComPtr<ID3D12Fence> fence;
    uint64_t fence_value{0};
    uint64_t buffer_fence_values[kBufferCount]{};
    ComPtr<ID3D12CommandAllocator> allocators[kBufferCount];
    ComPtr<ID3D12GraphicsCommandList> cmd_list;
    ComPtr<IDXGISwapChain3> swap_chain;
    ComPtr<ID3D12Resource> buffers[kBufferCount];
    uint32_t width{1};
    uint32_t height{1};
    uint64_t present_count{0};
};

namespace {

int32_t result_of(DcompSynth* synth, HRESULT hr) {
    if (SUCCEEDED(hr)) return kOk;
    return FAILED(synth->device->GetDeviceRemovedReason()) ? kDeviceLost : kFailed;
}

HRESULT acquire_buffers(DcompSynth* synth) {
    D3D12_CPU_DESCRIPTOR_HANDLE rtv = synth->rtv_heap->GetCPUDescriptorHandleForHeapStart();
    for (uint32_t i = 0; i < kBufferCount; ++i) {
        HRESULT hr = synth->swap_chain->GetBuffer(i, IID_PPV_ARGS(&synth->buffers[i]));
        if (FAILED(hr)) return hr;
        synth->device->CreateRenderTargetView(synth->buffers[i].Get(), nullptr, rtv);
        rtv.ptr += synth->rtv_stride;
        synth->buffer_fence_values[i] = 0;
    }
    return S_OK;
}

HRESULT wait_fence(DcompSynth* synth, uint64_t target) {
    if (synth->fence->GetCompletedValue() < target) {
        HRESULT hr = synth->fence->SetEventOnCompletion(target, synth->fence_event.get());
        if (FAILED(hr)) return hr;
        WaitForSingleObject(synth->fence_event.get(), INFINITE);
    }
    return synth->fence->GetCompletedValue() == UINT64_MAX ? DXGI_ERROR_DEVICE_REMOVED : S_OK;
}

HRESULT drain_gpu(DcompSynth* synth) {
    const uint64_t target = ++synth->fence_value;
    HRESULT hr = synth->queue->Signal(synth->fence.Get(), target);
    return FAILED(hr) ? hr : wait_fence(synth, target);
}

HRESULT init_synth(DcompSynth* synth) {
    ID3D12Device* device = synth->device.Get();
    D3D12_COMMAND_QUEUE_DESC qdesc{};
    qdesc.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    HRESULT hr = device->CreateCommandQueue(&qdesc, IID_PPV_ARGS(&synth->queue));
    if (FAILED(hr)) return hr;

    D3D12_DESCRIPTOR_HEAP_DESC heap_desc{};
    heap_desc.NumDescriptors = kBufferCount;
    heap_desc.Type = D3D12_DESCRIPTOR_HEAP_TYPE_RTV;
    hr = device->CreateDescriptorHeap(&heap_desc, IID_PPV_ARGS(&synth->rtv_heap));
    if (FAILED(hr)) return hr;
    synth->rtv_stride = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_RTV);

    synth->fence_event.reset(CreateEventW(nullptr, FALSE, FALSE, nullptr));
    if (!synth->fence_event) return HRESULT_FROM_WIN32(GetLastError());
    hr = device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&synth->fence));
    if (FAILED(hr)) return hr;

    for (auto& allocator : synth->allocators) {
        hr = device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&allocator));
        if (FAILED(hr)) return hr;
    }
    hr = device->CreateCommandList(
        0, D3D12_COMMAND_LIST_TYPE_DIRECT, synth->allocators[0].Get(), nullptr, IID_PPV_ARGS(&synth->cmd_list)
    );
    if (FAILED(hr)) return hr;
    synth->cmd_list->Close();

    ComPtr<IDXGIFactory4> factory;
    hr = CreateDXGIFactory2(0, IID_PPV_ARGS(&factory));
    if (FAILED(hr)) return hr;
    DXGI_SWAP_CHAIN_DESC1 desc{};
    desc.Width = synth->width;
    desc.Height = synth->height;
    desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    desc.SampleDesc.Count = 1;
    desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    desc.BufferCount = kBufferCount;
    desc.Scaling = DXGI_SCALING_STRETCH;
    desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    desc.AlphaMode = DXGI_ALPHA_MODE_PREMULTIPLIED;
    ComPtr<IDXGISwapChain1> sc1;
    hr = factory->CreateSwapChainForComposition(synth->queue.Get(), &desc, nullptr, &sc1);
    if (FAILED(hr)) return hr;
    hr = sc1.As(&synth->swap_chain);
    if (FAILED(hr)) return hr;
    return acquire_buffers(synth);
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
void record_scene(DcompSynth* synth, D3D12_CPU_DESCRIPTOR_HANDLE rtv, float phase) {
    const LONG w = static_cast<LONG>(synth->width);
    const LONG h = static_cast<LONG>(synth->height);

    const float background[4] = {
        0.06f + 0.05f * std::sin(phase * 0.9f),
        0.14f + 0.08f * std::sin(phase * 1.3f + 1.1f),
        0.24f + 0.10f * std::cos(phase * 0.7f),
        1.0f,
    };
    synth->cmd_list->ClearRenderTargetView(rtv, background, 0, nullptr);

    auto fill = [&](LONG l, LONG t, LONG r, LONG b, float red, float green, float blue) {
        const D3D12_RECT rect{std::clamp<LONG>(l, 0, w), std::clamp<LONG>(t, 0, h),
                              std::clamp<LONG>(r, 0, w), std::clamp<LONG>(b, 0, h)};
        if (rect.right > rect.left && rect.bottom > rect.top) {
            const float color[4] = {red, green, blue, 1.0f};
            synth->cmd_list->ClearRenderTargetView(rtv, color, 1, &rect);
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

HRESULT render(DcompSynth* synth, float phase) {
    const uint32_t idx = synth->swap_chain->GetCurrentBackBufferIndex();
    ID3D12Resource* buffer = synth->buffers[idx].Get();
    if (!buffer) return E_FAIL; // an earlier resize failed

    HRESULT hr = wait_fence(synth, synth->buffer_fence_values[idx]);
    if (FAILED(hr)) return hr;
    hr = synth->allocators[idx]->Reset();
    if (FAILED(hr)) return hr;
    hr = synth->cmd_list->Reset(synth->allocators[idx].Get(), nullptr);
    if (FAILED(hr)) return hr;

    D3D12_CPU_DESCRIPTOR_HANDLE rtv = synth->rtv_heap->GetCPUDescriptorHandleForHeapStart();
    rtv.ptr += static_cast<SIZE_T>(idx) * synth->rtv_stride;
    transition(synth->cmd_list.Get(), buffer, D3D12_RESOURCE_STATE_PRESENT, D3D12_RESOURCE_STATE_RENDER_TARGET);
    record_scene(synth, rtv, phase);
    transition(synth->cmd_list.Get(), buffer, D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_PRESENT);
    hr = synth->cmd_list->Close();
    if (FAILED(hr)) return hr;

    ID3D12CommandList* lists[] = {synth->cmd_list.Get()};
    synth->queue->ExecuteCommandLists(1, lists);
    const HRESULT present_hr = synth->swap_chain->Present(0, 0);

    // Track the submitted allocator even if Present failed.
    const uint64_t signal_value = ++synth->fence_value;
    hr = synth->queue->Signal(synth->fence.Get(), signal_value);
    if (SUCCEEDED(hr)) synth->buffer_fence_values[idx] = signal_value;
    if (FAILED(present_hr)) return present_hr;
    if (SUCCEEDED(hr)) ++synth->present_count;
    return hr;
}

struct ScreenDc {
    HDC dc{GetDC(nullptr)};
    ~ScreenDc() { if (dc) ReleaseDC(nullptr, dc); }
};

} // namespace

extern "C" {

DCOMP_TESTKIT_API int32_t dcomp_synth_create(uint64_t device, uint32_t width, uint32_t height, DcompSynth** out) {
    if (!out) return kFailed;
    *out = nullptr;
    if (device == 0) return kFailed;

    std::unique_ptr<DcompSynth> synth(new (std::nothrow) DcompSynth());
    if (!synth) return kFailed;
    synth->device = reinterpret_cast<ID3D12Device*>(static_cast<uintptr_t>(device));
    synth->width = std::max(1u, width);
    synth->height = std::max(1u, height);
    const int32_t res = result_of(synth.get(), init_synth(synth.get()));
    if (res == kOk) *out = synth.release();
    return res;
}

DCOMP_TESTKIT_API void dcomp_synth_destroy(DcompSynth* synth) {
    if (!synth) return;
    drain_gpu(synth);
    delete synth;
}

DCOMP_TESTKIT_API uint64_t dcomp_synth_get_swapchain(DcompSynth* synth) {
    return synth ? static_cast<uint64_t>(reinterpret_cast<uintptr_t>(synth->swap_chain.Get())) : 0;
}

DCOMP_TESTKIT_API int32_t dcomp_synth_resize(DcompSynth* synth, uint32_t width, uint32_t height) {
    if (!synth) return kFailed;
    const uint32_t w = std::max(1u, width);
    const uint32_t h = std::max(1u, height);
    if (w == synth->width && h == synth->height) return kOk;

    HRESULT hr = drain_gpu(synth);
    if (FAILED(hr)) return result_of(synth, hr);
    for (auto& buffer : synth->buffers) buffer.Reset();
    hr = synth->swap_chain->ResizeBuffers(kBufferCount, w, h, DXGI_FORMAT_B8G8R8A8_UNORM, 0);
    if (FAILED(hr)) return result_of(synth, hr);
    synth->width = w;
    synth->height = h;
    return result_of(synth, acquire_buffers(synth));
}

DCOMP_TESTKIT_API int32_t dcomp_synth_render_frame(DcompSynth* synth, float phase_seconds) {
    if (!synth || !std::isfinite(phase_seconds)) return kFailed;
    return result_of(synth, render(synth, phase_seconds));
}

DCOMP_TESTKIT_API uint64_t dcomp_synth_get_present_count(DcompSynth* synth) {
    return synth ? synth->present_count : 0;
}

DCOMP_TESTKIT_API int32_t dcomp_capture_client_bgra(
    uint64_t hwnd_val,
    uint8_t* out_bgra,
    uint32_t buf_bytes,
    uint32_t* out_width,
    uint32_t* out_height
) {
    HWND hwnd = reinterpret_cast<HWND>(static_cast<uintptr_t>(hwnd_val));
    RECT rc{};
    POINT origin{0, 0};
    if (!out_width || !out_height || !GetClientRect(hwnd, &rc) || rc.right <= 0 || rc.bottom <= 0 ||
        !ClientToScreen(hwnd, &origin)) {
        return kFailed;
    }
    *out_width = static_cast<uint32_t>(rc.right);
    *out_height = static_cast<uint32_t>(rc.bottom);
    const uint64_t needed = static_cast<uint64_t>(rc.right) * static_cast<uint64_t>(rc.bottom) * 4u;
    if (!out_bgra || buf_bytes < needed) return kFailed; // the size is still reported, so callers can probe

    ScreenDc screen;
    if (!screen.dc) return kFailed;
    HDC mem_dc = CreateCompatibleDC(screen.dc);
    if (!mem_dc) return kFailed;

    BITMAPINFO bmi{};
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = rc.right;
    bmi.bmiHeader.biHeight = -rc.bottom; // top-down
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;
    void* bits = nullptr;
    HBITMAP dib = CreateDIBSection(screen.dc, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
    int32_t res = kFailed;
    if (dib) {
        HGDIOBJ previous = SelectObject(mem_dc, dib);
        if (BitBlt(mem_dc, 0, 0, rc.right, rc.bottom, screen.dc, origin.x, origin.y, SRCCOPY | CAPTUREBLT)) {
            GdiFlush();
            std::memcpy(out_bgra, bits, static_cast<size_t>(needed));
            res = kOk;
        }
        SelectObject(mem_dc, previous);
        DeleteObject(dib);
    }
    DeleteDC(mem_dc);
    return res;
}

} // extern "C"
