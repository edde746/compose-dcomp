#include "dcomp_testkit.h"

#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdlib>
#include <cstring>
#include <iterator>
#include <new>

namespace {

constexpr int32_t kOk = 0;
constexpr int32_t kFailed = 1;
constexpr uint32_t kMaxDimension = 8192;

template <typename T>
T* from_u64(uint64_t value) {
    return reinterpret_cast<T*>(static_cast<uintptr_t>(value));
}

struct Buffer {
    wl_buffer* buffer{nullptr};
    uint8_t* pixels{nullptr};
    bool busy{false};
};

void buffer_release(void* data, wl_buffer*) {
    static_cast<Buffer*>(data)->busy = false;
}

const wl_buffer_listener kBufferListener = {.release = buffer_release};

} // namespace

struct DcompSynth {
    wl_display* display{nullptr};
    wl_surface* surface{nullptr};
    wl_event_queue* queue{nullptr};
    wl_registry* registry{nullptr};
    wl_shm* shm{nullptr};
    Buffer buffers[3];
    void* storage{nullptr};
    size_t storage_bytes{0};
    uint32_t width{0};
    uint32_t height{0};
    uint64_t present_count{0};
};

namespace {

void registry_global(void* data, wl_registry* registry, uint32_t name, const char* interface, uint32_t) {
    auto* synth = static_cast<DcompSynth*>(data);
    if (!synth->shm && std::strcmp(interface, wl_shm_interface.name) == 0) {
        synth->shm = static_cast<wl_shm*>(wl_registry_bind(registry, name, &wl_shm_interface, 1));
    }
}

void registry_global_remove(void*, wl_registry*, uint32_t) {}

const wl_registry_listener kRegistryListener = {
    .global = registry_global,
    .global_remove = registry_global_remove,
};

void release_buffers(DcompSynth* synth) {
    // Destroying a buffer the compositor still shows is allowed: its storage is unmapped here, never rewritten.
    for (Buffer& b : synth->buffers) {
        if (b.buffer) wl_buffer_destroy(b.buffer);
        b = {};
    }
    if (synth->storage) munmap(synth->storage, synth->storage_bytes);
    synth->storage = nullptr;
}

int32_t allocate_buffers(DcompSynth* synth, uint32_t width, uint32_t height) {
    if (width == 0 || height == 0 || width > kMaxDimension || height > kMaxDimension) return kFailed;
    const size_t frame_bytes = static_cast<size_t>(width) * height * 4u;
    const size_t total = frame_bytes * std::size(synth->buffers);
    if (total > INT32_MAX) return kFailed;

    const int fd = memfd_create("dcomp-testkit", MFD_CLOEXEC);
    if (fd < 0) return kFailed;
    void* storage = ftruncate(fd, static_cast<off_t>(total)) == 0
        ? mmap(nullptr, total, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0)
        : MAP_FAILED;
    if (storage == MAP_FAILED) {
        close(fd);
        return kFailed;
    }

    release_buffers(synth);
    synth->storage = storage;
    synth->storage_bytes = total;
    synth->width = width;
    synth->height = height;
    wl_shm_pool* pool = wl_shm_create_pool(synth->shm, fd, static_cast<int32_t>(total));
    size_t offset = 0;
    for (Buffer& b : synth->buffers) {
        b.pixels = static_cast<uint8_t*>(storage) + offset;
        b.buffer = wl_shm_pool_create_buffer(
            pool, static_cast<int32_t>(offset), static_cast<int32_t>(width), static_cast<int32_t>(height),
            static_cast<int32_t>(width * 4u), WL_SHM_FORMAT_XRGB8888
        );
        wl_buffer_add_listener(b.buffer, &kBufferListener, &b);
        offset += frame_bytes;
    }
    wl_shm_pool_destroy(pool);
    close(fd);
    return kOk;
}

// Animated gradient with a moving scan bar inside a solid 4 px border RGB(0, 255, 64) the harness looks for.
void draw(uint8_t* dst, uint32_t w, uint32_t h, float phase) {
    constexpr uint32_t kBorder = 4u;
    const int32_t bar_center = static_cast<int32_t>(std::fmod(std::max(0.0f, phase) * 0.35f, 1.0f) * static_cast<float>(w));
    const int32_t bar_half = std::max<int32_t>(10, static_cast<int32_t>(w / 24u));
    const float wave = 0.5f + 0.5f * std::sin(phase * 2.2f);
    const uint32_t base_r = static_cast<uint32_t>(26.0f + 42.0f * wave);
    const uint32_t base_g = static_cast<uint32_t>(48.0f + 56.0f * (1.0f - wave));
    const uint32_t base_b = static_cast<uint32_t>(105.0f + 75.0f * wave);

    for (uint32_t y = 0; y < h; ++y) {
        for (uint32_t x = 0; x < w; ++x, dst += 4) {
            uint32_t r = base_r + x * 48u / w;
            uint32_t g = base_g + y * 64u / h;
            uint32_t b = base_b;
            if (x < kBorder || y < kBorder || x + kBorder >= w || y + kBorder >= h) {
                r = 0u; g = 255u; b = 64u;
            } else if (std::abs(static_cast<int32_t>(x) - bar_center - static_cast<int32_t>(y / 4u)) <= bar_half) {
                r = 70u; g = 215u; b = 245u;
            }
            dst[0] = static_cast<uint8_t>(b);
            dst[1] = static_cast<uint8_t>(g);
            dst[2] = static_cast<uint8_t>(r);
            dst[3] = 255u;
        }
    }
}

} // namespace

DCOMP_TESTKIT_API int32_t dcomp_synth_create(
    uint64_t display, uint64_t surface, uint32_t width, uint32_t height, DcompSynth** out
) {
    if (!out) return kFailed;
    *out = nullptr;
    if (display == 0 || surface == 0) return kFailed;
    auto* synth = new (std::nothrow) DcompSynth();
    if (!synth) return kFailed;
    synth->display = from_u64<wl_display>(display);
    synth->surface = from_u64<wl_surface>(surface);
    synth->queue = wl_display_create_queue(synth->display);

    // Objects created through the wrapper (and everything derived from them) deliver events on the private queue.
    auto* wrapper = static_cast<wl_display*>(wl_proxy_create_wrapper(synth->display));
    wl_proxy_set_queue(reinterpret_cast<wl_proxy*>(wrapper), synth->queue);
    synth->registry = wl_display_get_registry(wrapper);
    wl_proxy_wrapper_destroy(wrapper);
    wl_registry_add_listener(synth->registry, &kRegistryListener, synth);

    if (wl_display_roundtrip_queue(synth->display, synth->queue) < 0 || !synth->shm ||
        allocate_buffers(synth, width, height) != kOk) {
        dcomp_synth_destroy(synth);
        return kFailed;
    }
    *out = synth;
    return kOk;
}

DCOMP_TESTKIT_API void dcomp_synth_destroy(DcompSynth* synth) {
    if (!synth) return;
    if (synth->present_count > 0) {
        wl_surface_attach(synth->surface, nullptr, 0, 0);
        wl_surface_commit(synth->surface);
    }
    release_buffers(synth);
    if (synth->shm) wl_shm_destroy(synth->shm);
    wl_registry_destroy(synth->registry);
    wl_event_queue_destroy(synth->queue);
    wl_display_flush(synth->display);
    delete synth;
}

DCOMP_TESTKIT_API int32_t dcomp_synth_resize(DcompSynth* synth, uint32_t width, uint32_t height) {
    if (!synth) return kFailed;
    if (synth->width == width && synth->height == height) return kOk;
    return allocate_buffers(synth, width, height);
}

DCOMP_TESTKIT_API int32_t dcomp_synth_render_frame(DcompSynth* synth, float phase_seconds) {
    if (!synth || !std::isfinite(phase_seconds)) return kFailed;
    if (wl_display_dispatch_queue_pending(synth->display, synth->queue) < 0) return kFailed;

    auto* target = std::find_if(
        std::begin(synth->buffers), std::end(synth->buffers), [](const Buffer& b) { return !b.busy; }
    );
    if (target == std::end(synth->buffers)) {
        // The compositor holds every buffer (e.g. several commits cached behind a parent commit): start a fresh set
        // instead of dropping the frame or drawing into a buffer in use.
        if (allocate_buffers(synth, synth->width, synth->height) != kOk) return kFailed;
        target = std::begin(synth->buffers);
    }

    draw(target->pixels, synth->width, synth->height, phase_seconds);
    target->busy = true;
    wl_surface_attach(synth->surface, target->buffer, 0, 0);
    wl_surface_damage_buffer(
        synth->surface, 0, 0, static_cast<int32_t>(synth->width), static_cast<int32_t>(synth->height)
    );
    wl_surface_commit(synth->surface);
    wl_display_flush(synth->display);
    ++synth->present_count;
    return kOk;
}

DCOMP_TESTKIT_API uint64_t dcomp_synth_get_present_count(DcompSynth* synth) {
    return synth ? synth->present_count : 0;
}
