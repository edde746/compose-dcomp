// The synthetic underlay's hazards, on a WARP device without a window: the queue is stalled with a fence wait the test
// controls, Signal fails through a test seam, and Present waits for the test's UI thread to pump through another.
// Usage: win_synth_underlay_test [destroy|signal|present|resize]... (all by default). Prints a RESULT line per check.

#include "dcomp_host_internal.h"

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <thread>
#include <utility>

namespace {

const char* g_check = "setup";

[[noreturn]] void fail(const char* msg) {
    std::printf("RESULT: %s FAIL: %s\n", g_check, msg);
    std::fflush(stdout);
    TerminateProcess(GetCurrentProcess(), 1);
    std::abort();
}

void require(bool cond, const char* msg) {
    if (!cond) fail(msg);
}

// Fails the check unless the scope ends within ms (a hung call never returns, so the process ends here).
class Deadline {
public:
    Deadline(const char* what, DWORD ms) : done_(CreateEventW(nullptr, TRUE, FALSE, nullptr)) {
        thread_ = std::thread([this, what, ms] {
            if (WaitForSingleObject(done_, ms) == WAIT_TIMEOUT) fail(what);
        });
    }
    ~Deadline() {
        SetEvent(done_);
        thread_.join();
        CloseHandle(done_);
    }
private:
    HANDLE done_;
    std::thread thread_;
};

bool wait_until(const std::function<bool()>& pred, DWORD ms, bool pump = false) {
    const ULONGLONG end = GetTickCount64() + ms;
    for (;;) {
        if (pump) {
            MSG msg;
            while (PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE)) DispatchMessageW(&msg);
        }
        if (pred()) return true;
        if (GetTickCount64() >= end) return false;
        Sleep(5);
    }
}

ULONG refs(IUnknown* p) {
    p->AddRef();
    return p->Release();
}

struct Gpu {
    ComPtr<IDXGIFactory6> factory;
    ComPtr<ID3D12Device> device;
    DcompWindow* win = nullptr;
};

Gpu g_gpu;

DcompSyntheticUnderlay* create(uint32_t w, uint32_t h) {
    DcompSyntheticUnderlay* s = nullptr;
    require(dcomp_synth_underlay_create(g_gpu.win, w, h, &s) == DCOMP_OK && s, "dcomp_synth_underlay_create failed");
    require(dcomp_synth_underlay_render_frame(s, 0.0f) == DCOMP_OK, "the first frame failed");
    require(wait_until([s] { return dcomp_synth_underlay_get_present_count(s) >= 1; }, 2000),
            "the first frame wasn't presented");
    return s;
}

DXGI_SWAP_CHAIN_DESC1 desc(DcompSyntheticUnderlay* s) {
    DXGI_SWAP_CHAIN_DESC1 d{};
    s->swap_chain->GetDesc1(&d);
    return d;
}

// A fence wait ahead of everything the surface submits from now on, until the gate is signaled.
ComPtr<ID3D12Fence> stall_queue(DcompSyntheticUnderlay* s) {
    ComPtr<ID3D12Fence> gate;
    require(SUCCEEDED(g_gpu.device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&gate))), "CreateFence failed");
    require(SUCCEEDED(s->command_queue->Wait(gate.Get(), 1)), "queue Wait failed");
    return gate;
}

// Destroys s (bounded) and requires its swap chain released once the queue ran.
void destroy_and_require_released(DcompSyntheticUnderlay* s) {
    IDXGISwapChain3* sc = s->swap_chain.Get();
    sc->AddRef();
    {
        Deadline d("destroy didn't return", 2000);
        dcomp_synth_underlay_destroy(s);
    }
    require(wait_until([sc] { return refs(sc) == 1; }, 5000), "the destroyed surface didn't release its swap chain");
    sc->Release();
}

// 1. Destroy while the queue can't run: returns at once, keeps the objects the queue uses, releases them after.
void check_destroy() {
    DcompSyntheticUnderlay* s = create(64, 64);
    ComPtr<ID3D12Fence> gate = stall_queue(s);
    require(dcomp_synth_underlay_render_frame(s, 0.1f) == DCOMP_OK, "the stalled frame failed");
    require(wait_until([s] { return dcomp_synth_underlay_get_present_count(s) >= 2; }, 2000),
            "the frame behind the stalled queue wasn't presented");
    IDXGISwapChain3* sc = s->swap_chain.Get();
    sc->AddRef();
    {
        Deadline d("destroy waited for a queue that can't run", 2000);
        dcomp_synth_underlay_destroy(s);
    }
    Sleep(300);
    const ULONG retained = refs(sc);
    require(retained > 1, "the swap chain was released while its queue hadn't run");
    gate->Signal(1);
    require(wait_until([sc] { return refs(sc) == 1; }, 5000), "the swap chain wasn't released once its queue ran");
    sc->Release();
}

// 2. A Signal that fails: nothing waits for the value it didn't signal; a resize and the destroy still complete.
std::atomic<int> g_failing_signals{0};
std::atomic<int> g_failed_signals{0};

HRESULT failing_signal(ID3D12CommandQueue* queue, ID3D12Fence* fence, UINT64 value) {
    if (g_failing_signals.load() > 0) {
        g_failing_signals.fetch_sub(1);
        g_failed_signals.fetch_add(1);
        return E_FAIL;
    }
    return queue->Signal(fence, value);
}

void check_signal() {
    DcompSyntheticUnderlay* s = create(64, 64);
    g_failing_signals = 1;
    g_synth_test_hooks.signal.store(failing_signal);
    dcomp_synth_underlay_render_frame(s, 0.2f);
    require(wait_until([] { return g_failed_signals.load() == 1; }, 2000), "the failing Signal never ran");
    // As a producer would: a resize, then frames until it shows.
    dcomp_synth_underlay_resize(s, 96, 80);
    float phase = 0.3f;
    const bool resized = wait_until([&] {
        dcomp_synth_underlay_render_frame(s, phase += 0.02f);
        return desc(s).Width == 96 && desc(s).Height == 80;
    }, 2000);
    require(resized, "a resize after a failed Signal never applied");
    destroy_and_require_released(s);
    g_synth_test_hooks.signal.store(nullptr);
}

// 3. Present waiting for the UI thread (DXGI may wait for the window's message thread): the UI thread's calls don't
// wait for it.
HWND g_ui_hwnd = nullptr;
HANDLE g_in_present = nullptr;
std::atomic<bool> g_block_present{false};

HRESULT ui_waiting_present(IDXGISwapChain3* sc) {
    if (g_block_present.exchange(false)) {
        SetEvent(g_in_present);
        SendMessageW(g_ui_hwnd, WM_NULL, 0, 0);
    }
    return sc->Present(0, 0);
}

void check_present() {
    WNDCLASSW wc{};
    wc.lpfnWndProc = DefWindowProcW;
    wc.hInstance = GetModuleHandleW(nullptr);
    wc.lpszClassName = L"win_synth_underlay_test";
    RegisterClassW(&wc);
    g_ui_hwnd = CreateWindowExW(0, wc.lpszClassName, L"", 0, 0, 0, 0, 0, HWND_MESSAGE, nullptr, wc.hInstance, nullptr);
    require(g_ui_hwnd != nullptr, "CreateWindowExW failed");
    g_in_present = CreateEventW(nullptr, TRUE, FALSE, nullptr);

    DcompSyntheticUnderlay* s = create(64, 64);
    g_block_present = true;
    g_synth_test_hooks.present.store(ui_waiting_present);
    std::thread producer([s] { dcomp_synth_underlay_render_frame(s, 0.5f); });
    require(WaitForSingleObject(g_in_present, 2000) == WAIT_OBJECT_0, "the frame's Present never ran");
    {
        // The UI thread, not pumping messages while Present waits for it to.
        Deadline d("the UI thread's resize waited for a Present that waits for the UI thread", 2000);
        dcomp_synth_underlay_resize(s, 72, 40);
        dcomp_synth_underlay_get_swapchain(s);
    }
    require(wait_until([s] { return desc(s).Width == 72 && desc(s).Height == 40; }, 2000, true),
            "the resize wasn't applied once the UI thread pumped");
    producer.join();
    g_synth_test_hooks.present.store(nullptr);
    destroy_and_require_released(s);
    DestroyWindow(g_ui_hwnd);
}

// 4. A resize deferred while the queue can't run is applied once it ran, with no further call.
void check_resize() {
    DcompSyntheticUnderlay* s = create(64, 64);
    ComPtr<ID3D12Fence> gate = stall_queue(s);
    require(dcomp_synth_underlay_render_frame(s, 0.4f) == DCOMP_OK, "the stalled frame failed");
    require(wait_until([s] { return dcomp_synth_underlay_get_present_count(s) >= 2; }, 2000),
            "the frame behind the stalled queue wasn't presented");
    {
        Deadline d("resize waited for a queue that can't run", 2000);
        require(dcomp_synth_underlay_resize(s, 128, 72) == DCOMP_OK, "the deferred resize failed");
    }
    require(desc(s).Width == 64, "the resize applied while the queue hadn't run");
    const uint64_t presents = dcomp_synth_underlay_get_present_count(s);
    gate->Signal(1);
    require(wait_until([s] { return desc(s).Width == 128 && desc(s).Height == 72; }, 2000),
            "the deferred resize wasn't applied without another call");
    require(wait_until([s, presents] { return dcomp_synth_underlay_get_present_count(s) > presents; }, 2000),
            "the latest frame wasn't shown at the new size");
    destroy_and_require_released(s);
}

// Null, or why the checks can't run here: no WARP device, or no composition swap chain (a session without DWM, such
// as a service's).
const char* setup() {
    if (FAILED(CreateDXGIFactory2(0, IID_PPV_ARGS(&g_gpu.factory)))) return "no DXGI factory";
    ComPtr<IDXGIAdapter> warp;
    if (FAILED(g_gpu.factory->EnumWarpAdapter(IID_PPV_ARGS(&warp)))) return "no WARP adapter";
    if (FAILED(D3D12CreateDevice(warp.Get(), D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&g_gpu.device)))) return "no WARP D3D12 device";
    g_gpu.win = new DcompWindow();
    g_gpu.win->device = g_gpu.device;
    g_gpu.win->dxgi_factory = g_gpu.factory;
    DcompSyntheticUnderlay* probe = nullptr;
    if (dcomp_synth_underlay_create(g_gpu.win, 16, 16, &probe) != DCOMP_OK) return "no composition swap chain";
    dcomp_synth_underlay_destroy(probe);
    return nullptr;
}

}  // namespace

int main(int argc, char** argv) {
    if (const char* missing = setup()) {
        std::printf("RESULT: win_synth_underlay_test SKIPPED: %s\n", missing);
        return 0;
    }
    const std::pair<const char*, void (*)()> checks[] = {
        {"destroy", check_destroy},
        {"signal", check_signal},
        {"present", check_present},
        {"resize", check_resize},
    };
    for (const auto& [name, run] : checks) {
        bool selected = argc < 2;
        for (int i = 1; i < argc; ++i) selected |= std::strcmp(argv[i], name) == 0;
        if (!selected) continue;
        g_check = name;
        run();
        std::printf("RESULT: %s PASS\n", name);
        std::fflush(stdout);
    }
    return 0;
}
