// The synthetic underlay's hazards, on a WARP device without a window: the queue is stalled with a fence wait the test
// controls, Signal fails through a test seam, and Present waits for the test's UI thread to pump through another.
// Usage: win_synth_underlay_test [destroy|signal|present|resize|resize-order|budget|budget-present|unload]... (all by default). Prints a
// RESULT line per check. Exits 77 (CTest's skip) only in a session without DWM (a service's, session 0), unless
// COMPOSE_DCOMP_REQUIRE_SYNTH_TEST=1; any other setup failure fails.

#include "dcomp_host_internal.h"

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <thread>
#include <string>
#include <utility>
#include <vector>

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

// 5. An older resize that fails after a newer one was asked for doesn't erase the newer one.
HANDLE g_in_resize = nullptr;
HANDLE g_release_resize = nullptr;
std::atomic<bool> g_fail_next_resize{false};

HRESULT held_failing_resize(IDXGISwapChain3* sc, UINT w, UINT h) {
    if (g_fail_next_resize.exchange(false)) {
        SetEvent(g_in_resize);
        WaitForSingleObject(g_release_resize, 5000);
        return DXGI_ERROR_INVALID_CALL;
    }
    return sc->ResizeBuffers(kSwapChainBufferCount, w, h, DXGI_FORMAT_B8G8R8A8_UNORM, 0);
}

void check_resize_order() {
    g_in_resize = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    g_release_resize = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    DcompSyntheticUnderlay* s = create(64, 64);
    g_fail_next_resize = true;
    g_synth_test_hooks.resize.store(held_failing_resize);
    dcomp_synth_underlay_resize(s, 100, 50);
    require(WaitForSingleObject(g_in_resize, 2000) == WAIT_OBJECT_0, "the first resize never ran");
    dcomp_synth_underlay_resize(s, 120, 60);
    SetEvent(g_release_resize);
    require(wait_until([s] { return desc(s).Width == 120 && desc(s).Height == 60; }, 2000),
            "the older resize's failure erased the newer resize");
    g_synth_test_hooks.resize.store(nullptr);
    destroy_and_require_released(s);
}

// 6. Underlays destroyed while their queue can't run keep their objects, but only so many: then create fails, until
// their queues ran and they released everything.
void check_budget() {
    std::vector<ComPtr<ID3D12Fence>> gates;
    std::vector<IDXGISwapChain3*> swap_chains;
    for (uint32_t i = 0; i < kSynthMaxRetaining; ++i) {
        DcompSyntheticUnderlay* s = create(32, 32);
        gates.push_back(stall_queue(s));
        dcomp_synth_underlay_render_frame(s, 0.1f);
        require(wait_until([s] { return dcomp_synth_underlay_get_present_count(s) >= 2; }, 2000),
                "the frame behind the stalled queue wasn't presented");
        swap_chains.push_back(s->swap_chain.Get());
        swap_chains.back()->AddRef();
        dcomp_synth_underlay_destroy(s);
    }
    auto create_result = [] {
        DcompSyntheticUnderlay* t = nullptr;
        const DcompResult r = dcomp_synth_underlay_create(g_gpu.win, 16, 16, &t);
        if (r == DCOMP_OK) dcomp_synth_underlay_destroy(t);
        return r;
    };
    require(wait_until([&] { return create_result() == DCOMP_ERR_OUT_OF_MEMORY; }, 3000),
            "underlays waiting for their queue had no bound");
    for (auto& g : gates) g->Signal(1);
    for (IDXGISwapChain3* sc : swap_chains) {
        require(wait_until([sc] { return refs(sc) == 1; }, 5000), "a retained underlay wasn't released once its queue ran");
        sc->Release();
    }
    require(wait_until([&] { return create_result() == DCOMP_OK; }, 2000), "create still failed once they were released");
}

// 7. Destroyed underlays whose thread is still inside Present count against the bound at once: create fails while
// they are held, and works again once they return and release everything.
HANDLE g_release_presents = nullptr;
std::atomic<int> g_held_presents{0};

HRESULT held_present(IDXGISwapChain3* sc) {
    g_held_presents.fetch_add(1);
    WaitForSingleObject(g_release_presents, 10000);
    return sc->Present(0, 0);
}

void check_budget_present() {
    g_release_presents = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    std::vector<DcompSyntheticUnderlay*> held;
    for (uint32_t i = 0; i < kSynthMaxRetaining; ++i) held.push_back(create(32, 32));
    std::vector<IDXGISwapChain3*> swap_chains;
    g_synth_test_hooks.present.store(held_present);
    for (DcompSyntheticUnderlay* s : held) {
        swap_chains.push_back(s->swap_chain.Get());
        swap_chains.back()->AddRef();
        dcomp_synth_underlay_render_frame(s, 0.2f);
    }
    require(wait_until([] { return g_held_presents.load() == static_cast<int>(kSynthMaxRetaining); }, 2000),
            "the frames' Present calls never ran");
    for (DcompSyntheticUnderlay* s : held) dcomp_synth_underlay_destroy(s);
    DcompSyntheticUnderlay* extra = nullptr;
    require(dcomp_synth_underlay_create(g_gpu.win, 16, 16, &extra) == DCOMP_ERR_OUT_OF_MEMORY,
            "underlays destroyed inside Present weren't counted against the bound");
    SetEvent(g_release_presents);
    g_synth_test_hooks.present.store(nullptr);
    for (IDXGISwapChain3* sc : swap_chains) {
        require(wait_until([sc] { return refs(sc) == 1; }, 5000), "an underlay held in Present wasn't released after it");
        sc->Release();
    }
    require(dcomp_synth_underlay_create(g_gpu.win, 16, 16, &extra) == DCOMP_OK, "create still failed once they were released");
    dcomp_synth_underlay_destroy(extra);
}

// 8. The DLL unloaded (FreeLibrary) after destroy while an underlay's queue can't run: its thread keeps the DLL loaded
// until it ends, then the DLL unloads.
void check_unload() {
    wchar_t path[MAX_PATH];
    const DWORD n = GetModuleFileNameW(nullptr, path, MAX_PATH);
    require(n > 0 && n < MAX_PATH, "GetModuleFileNameW failed");
    std::wstring dll(path, n);
    dll = dll.substr(0, dll.find_last_of(L'\\') + 1) + L"dcomp_host.dll";
    require(GetModuleHandleW(L"dcomp_host.dll") == nullptr, "dcomp_host.dll was already loaded");
    HMODULE lib = LoadLibraryW(dll.c_str());
    require(lib != nullptr, "LoadLibraryW(dcomp_host.dll) failed");
    auto proc = [lib](const char* name) {
        FARPROC f = GetProcAddress(lib, name);
        require(f != nullptr, name);
        return f;
    };
    auto init = reinterpret_cast<DcompResult (*)(uint32_t, uint32_t)>(proc("dcomp_global_init"));
    auto shutdown = reinterpret_cast<void (*)()>(proc("dcomp_global_shutdown"));
    auto create_fn = reinterpret_cast<DcompResult (*)(DcompWindow*, uint32_t, uint32_t, DcompSyntheticUnderlay**)>(
        proc("dcomp_synth_underlay_create"));
    auto render_fn = reinterpret_cast<DcompResult (*)(DcompSyntheticUnderlay*, float)>(proc("dcomp_synth_underlay_render_frame"));
    auto presents_fn = reinterpret_cast<uint64_t (*)(DcompSyntheticUnderlay*)>(proc("dcomp_synth_underlay_get_present_count"));
    auto destroy_fn = reinterpret_cast<void (*)(DcompSyntheticUnderlay*)>(proc("dcomp_synth_underlay_destroy"));

    require(init(DCOMP_HOST_ABI_VERSION, 0) == DCOMP_OK, "dcomp_global_init failed");
    DcompSyntheticUnderlay* s = nullptr;
    require(create_fn(g_gpu.win, 64, 64, &s) == DCOMP_OK && s, "the DLL's dcomp_synth_underlay_create failed");
    render_fn(s, 0.0f);
    require(wait_until([&] { return presents_fn(s) >= 1; }, 2000), "the DLL's first frame wasn't presented");
    ComPtr<ID3D12Fence> gate = stall_queue(s);
    render_fn(s, 0.1f);
    require(wait_until([&] { return presents_fn(s) >= 2; }, 2000), "the DLL's stalled frame wasn't presented");
    destroy_fn(s);
    shutdown();
    FreeLibrary(lib);
    require(GetModuleHandleW(L"dcomp_host.dll") != nullptr, "the DLL unloaded while its underlay's thread still ran");
    gate->Signal(1);
    require(wait_until([] { return GetModuleHandleW(L"dcomp_host.dll") == nullptr; }, 5000),
            "the DLL stayed loaded once its underlay's thread ended");
}

void setup() {
    g_check = "setup";
    require(SUCCEEDED(CreateDXGIFactory2(0, IID_PPV_ARGS(&g_gpu.factory))), "no DXGI factory");
    ComPtr<IDXGIAdapter> warp;
    require(SUCCEEDED(g_gpu.factory->EnumWarpAdapter(IID_PPV_ARGS(&warp))), "no WARP adapter");
    require(SUCCEEDED(D3D12CreateDevice(warp.Get(), D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&g_gpu.device))),
            "no WARP D3D12 device");
    g_gpu.win = new DcompWindow();
    g_gpu.win->device = g_gpu.device;
    g_gpu.win->dxgi_factory = g_gpu.factory;
}

// A session without DWM, where no composition swap chain can be made: a service's (session 0), as over ssh.
bool in_service_session() {
    DWORD session = 0;
    return ProcessIdToSessionId(GetCurrentProcessId(), &session) && session == 0;
}

}  // namespace

int main(int argc, char** argv) {
    if (in_service_session()) {
        char required[8] = {};
        if (GetEnvironmentVariableA("COMPOSE_DCOMP_REQUIRE_SYNTH_TEST", required, sizeof(required)) > 0 &&
            std::strcmp(required, "1") == 0) {
            std::printf("RESULT: win_synth_underlay_test FAIL: required, but this session (0) has no DWM\n");
            return 1;
        }
        std::printf("RESULT: win_synth_underlay_test SKIPPED: this session (0) has no DWM\n");
        return 77;
    }
    setup();
    const std::pair<const char*, void (*)()> checks[] = {
        {"destroy", check_destroy},
        {"signal", check_signal},
        {"present", check_present},
        {"resize", check_resize},
        {"resize-order", check_resize_order},
        {"budget", check_budget},
        {"budget-present", check_budget_present},
        {"unload", check_unload},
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
