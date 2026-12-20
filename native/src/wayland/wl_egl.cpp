#include "wl_host_internal.h"

#include <dlfcn.h>
#include <sys/eventfd.h>
#include <unistd.h>

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>

// Compile-time C ABI parity verification (Linux x64 & arm64 <-> Windows x64/arm64 <-> Kotlin FFM)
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

static_assert(sizeof(DcompWindowConfig) == 64, "DcompWindowConfig must be 64 bytes");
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

WlGlobalState g_wl_state;

using GrGLFuncPtr = void (*)();
static GrGLFuncPtr wl_egl_get_proc(void* ctx, const char* name) {
    if (!name) return nullptr;
    __eglMustCastToProperFunctionPointerType p = eglGetProcAddress(name);
    if (p) {
        return reinterpret_cast<GrGLFuncPtr>(p);
    }
    if (ctx) {
        void* sym = dlsym(ctx, name);
        if (sym) {
            return reinterpret_cast<GrGLFuncPtr>(sym);
        }
    }
    void* fallback = dlsym(RTLD_DEFAULT, name);
    return reinterpret_cast<GrGLFuncPtr>(fallback);
}

static void GL_APIENTRY wl_gl_debug_callback(
    GLenum source,
    GLenum type,
    GLuint id,
    GLenum severity,
    GLsizei length,
    const GLchar* message,
    const void* userParam
) {
    (void)source;
    (void)length;
    (void)userParam;
    if (type == GL_DEBUG_TYPE_ERROR_KHR || severity == GL_DEBUG_SEVERITY_HIGH_KHR) {
        g_wl_state.debug_error_count.fetch_add(1, std::memory_order_relaxed);
        std::fprintf(stderr, "[dcomp_host][GL ERROR][id=%u] %s\n", id, message ? message : "(null)");
        std::fflush(stderr);
    } else if (severity == GL_DEBUG_SEVERITY_MEDIUM_KHR) {
        std::fprintf(stderr, "[dcomp_host][GL WARN][id=%u] %s\n", id, message ? message : "(null)");
        std::fflush(stderr);
    }
}

static void frame_callback_done(void* data, wl_callback* cb, uint32_t callback_time) {
    (void)callback_time;
    auto* win = static_cast<DcompWindow*>(data);
    if (cb) {
        wl_callback_destroy(cb);
    }
    if (win) {
        if (win->frame_cb == cb) {
            win->frame_cb = nullptr;
        }
        win->frame_ready.store(true, std::memory_order_release);
    }
}

static const wl_callback_listener kFrameCbListener = {
    .done = frame_callback_done,
};

void wl_egl_arm_frame_callback(DcompWindow* win) {
    if (!win || !win->surface) return;
    if (win->frame_cb) {
        wl_callback_destroy(win->frame_cb);
        win->frame_cb = nullptr;
    }
    win->frame_ready.store(false, std::memory_order_release);
    win->frame_cb = wl_surface_frame(win->surface);
    if (win->frame_cb) {
        wl_callback_add_listener(win->frame_cb, &kFrameCbListener, win);
    } else {
        win->frame_ready.store(true, std::memory_order_release);
    }
}

static bool str_contains_ci(const std::string& hay, const char* needle) {
    if (!needle || !*needle) return false;
    const size_t nlen = std::strlen(needle);
    if (hay.size() < nlen) return false;
    for (size_t i = 0; i + nlen <= hay.size(); ++i) {
        bool match = true;
        for (size_t j = 0; j < nlen; ++j) {
            char a = hay[i + j];
            char b = needle[j];
            if (a >= 'A' && a <= 'Z') a = static_cast<char>(a - 'A' + 'a');
            if (b >= 'A' && b <= 'Z') b = static_cast<char>(b - 'A' + 'a');
            if (a != b) { match = false; break; }
        }
        if (match) return true;
    }
    return false;
}

DcompResult wl_egl_init(DcompWindow* win) {
    if (!win || !win->display || !win->surface) {
        return DCOMP_ERR_INVALID_ARG;
    }

    const bool use_debug = win->debug_layer || g_wl_state.debug_layer_enabled.load(std::memory_order_relaxed);
    const bool want_sw = win->prefer_software;
    win->debug_layer_active = false;

    if (!win->gles_dl) {
        win->gles_dl = dlopen("libGLESv2.so.2", RTLD_LAZY | RTLD_LOCAL);
        if (!win->gles_dl) {
            win->gles_dl = dlopen("libGLESv2.so", RTLD_LAZY | RTLD_LOCAL);
        }
    }

    // Honor software rendering request cleanly on Mesa
    const char* prev_sw_env = std::getenv("LIBGL_ALWAYS_SOFTWARE");
    std::string saved_sw_val = prev_sw_env ? prev_sw_env : "";
    bool had_sw_env = (prev_sw_env != nullptr);
    if (want_sw) {
        setenv("LIBGL_ALWAYS_SOFTWARE", "1", 1);
    }

    auto get_platform_display = reinterpret_cast<PFNEGLGETPLATFORMDISPLAYEXTPROC>(
        eglGetProcAddress("eglGetPlatformDisplayEXT")
    );
    if (get_platform_display) {
        win->egl_display = get_platform_display(EGL_PLATFORM_WAYLAND_KHR, win->display, nullptr);
    } else {
        win->egl_display = eglGetDisplay(reinterpret_cast<EGLNativeDisplayType>(win->display));
    }
    if (win->egl_display == EGL_NO_DISPLAY) {
        std::fprintf(stderr, "[dcomp_host][wl] eglGetPlatformDisplay(WAYLAND) failed: 0x%x\n", eglGetError());
        if (want_sw) {
            if (had_sw_env) setenv("LIBGL_ALWAYS_SOFTWARE", saved_sw_val.c_str(), 1);
            else unsetenv("LIBGL_ALWAYS_SOFTWARE");
        }
        return DCOMP_ERR_D3D12;
    }

    EGLint major = 0, minor = 0;
    if (!eglInitialize(win->egl_display, &major, &minor)) {
        std::fprintf(stderr, "[dcomp_host][wl] eglInitialize failed: 0x%x\n", eglGetError());
        win->egl_display = EGL_NO_DISPLAY;
        if (want_sw) {
            if (had_sw_env) setenv("LIBGL_ALWAYS_SOFTWARE", saved_sw_val.c_str(), 1);
            else unsetenv("LIBGL_ALWAYS_SOFTWARE");
        }
        return DCOMP_ERR_D3D12;
    }

    if (want_sw) {
        if (had_sw_env) setenv("LIBGL_ALWAYS_SOFTWARE", saved_sw_val.c_str(), 1);
        else unsetenv("LIBGL_ALWAYS_SOFTWARE");
    }

    if (!eglBindAPI(EGL_OPENGL_ES_API)) {
        std::fprintf(stderr, "[dcomp_host][wl] eglBindAPI(EGL_OPENGL_ES_API) failed: 0x%x\n", eglGetError());
        wl_egl_destroy(win);
        return DCOMP_ERR_D3D12;
    }

    const EGLint cfg_attribs_es3[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_STENCIL_SIZE, 8,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_NONE,
    };
    EGLint num_cfg = 0;
    if (!eglChooseConfig(win->egl_display, cfg_attribs_es3, &win->egl_config, 1, &num_cfg) || num_cfg < 1) {
        const EGLint cfg_attribs_es2[] = {
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8,
            EGL_STENCIL_SIZE, 8,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_NONE,
        };
        if (!eglChooseConfig(win->egl_display, cfg_attribs_es2, &win->egl_config, 1, &num_cfg) || num_cfg < 1) {
            std::fprintf(stderr, "[dcomp_host][wl] eglChooseConfig failed: 0x%x\n", eglGetError());
            wl_egl_destroy(win);
            return DCOMP_ERR_D3D12;
        }
    }

    const EGLint ctx_attribs_debug[] = {
        EGL_CONTEXT_MAJOR_VERSION, 3,
        EGL_CONTEXT_MINOR_VERSION, 0,
        EGL_CONTEXT_OPENGL_DEBUG, EGL_TRUE,
        EGL_NONE,
    };
    const EGLint ctx_attribs_rel[] = {
        EGL_CONTEXT_MAJOR_VERSION, 3,
        EGL_CONTEXT_MINOR_VERSION, 0,
        EGL_NONE,
    };
    win->egl_context = eglCreateContext(
        win->egl_display,
        win->egl_config,
        EGL_NO_CONTEXT,
        use_debug ? ctx_attribs_debug : ctx_attribs_rel
    );
    if (win->egl_context == EGL_NO_CONTEXT && use_debug) {
        win->egl_context = eglCreateContext(win->egl_display, win->egl_config, EGL_NO_CONTEXT, ctx_attribs_rel);
    }
    if (win->egl_context == EGL_NO_CONTEXT) {
        const EGLint ctx_attribs_es2[] = {
            EGL_CONTEXT_MAJOR_VERSION, 2,
            EGL_NONE,
        };
        win->egl_context = eglCreateContext(win->egl_display, win->egl_config, EGL_NO_CONTEXT, ctx_attribs_es2);
    }
    if (win->egl_context == EGL_NO_CONTEXT) {
        std::fprintf(stderr, "[dcomp_host][wl] eglCreateContext failed: 0x%x\n", eglGetError());
        wl_egl_destroy(win);
        return DCOMP_ERR_D3D12;
    }
    g_wl_state.live_egl_contexts.fetch_add(1, std::memory_order_relaxed);

    const uint32_t w = std::max<uint32_t>(1u, win->width_px);
    const uint32_t h = std::max<uint32_t>(1u, win->height_px);
    win->egl_window = wl_egl_window_create(win->surface, static_cast<int>(w), static_cast<int>(h));
    if (!win->egl_window) {
        std::fprintf(stderr, "[dcomp_host][wl] wl_egl_window_create failed\n");
        wl_egl_destroy(win);
        return DCOMP_ERR_D3D12;
    }

    win->egl_surface = eglCreateWindowSurface(
        win->egl_display,
        win->egl_config,
        reinterpret_cast<EGLNativeWindowType>(win->egl_window),
        nullptr
    );
    if (win->egl_surface == EGL_NO_SURFACE) {
        std::fprintf(stderr, "[dcomp_host][wl] eglCreateWindowSurface failed: 0x%x\n", eglGetError());
        wl_egl_destroy(win);
        return DCOMP_ERR_D3D12;
    }

    if (!eglMakeCurrent(win->egl_display, win->egl_surface, win->egl_surface, win->egl_context)) {
        std::fprintf(stderr, "[dcomp_host][wl] eglMakeCurrent failed: 0x%x\n", eglGetError());
        wl_egl_destroy(win);
        return DCOMP_ERR_D3D12;
    }

    // Never block inside eglSwapBuffers: frame pacing is driven cleanly by wl_surface::frame callbacks
    eglSwapInterval(win->egl_display, 0);

    // Allow premultiplied alpha transparency over Wayland underlay subsurfaces
    wl_surface_set_opaque_region(win->surface, nullptr);

    // Query GL renderer & software detection
    const auto* renderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
    const auto* vendor = reinterpret_cast<const char*>(glGetString(GL_VENDOR));
    win->adapter_name = renderer ? renderer : (vendor ? vendor : "Wayland EGL");
    win->is_software = want_sw ||
                       str_contains_ci(win->adapter_name, "llvmpipe") ||
                       str_contains_ci(win->adapter_name, "softpipe") ||
                       str_contains_ci(win->adapter_name, "swrast");

    if (use_debug) {
        auto debug_cb = reinterpret_cast<PFNGLDEBUGMESSAGECALLBACKKHRPROC>(
            eglGetProcAddress("glDebugMessageCallbackKHR")
        );
        if (!debug_cb) {
            debug_cb = reinterpret_cast<PFNGLDEBUGMESSAGECALLBACKKHRPROC>(
                eglGetProcAddress("glDebugMessageCallback")
            );
        }
        if (debug_cb) {
            glEnable(GL_DEBUG_OUTPUT_KHR);
            glEnable(GL_DEBUG_OUTPUT_SYNCHRONOUS_KHR);
            debug_cb(wl_gl_debug_callback, win);
            win->debug_layer_active = true;
        } else {
            // Even if KHR_debug isn't exposed, glGetError/eglGetError checking is active
            win->debug_layer_active = true;
        }
    }

    win->egl_valid = true;
    win->frame_ready.store(true, std::memory_order_release);
    return DCOMP_OK;
}

void wl_egl_destroy(DcompWindow* win) {
    if (!win) return;

    if (win->frame_cb) {
        wl_callback_destroy(win->frame_cb);
        win->frame_cb = nullptr;
    }

    if (win->egl_display != EGL_NO_DISPLAY) {
        eglMakeCurrent(win->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (win->egl_surface != EGL_NO_SURFACE) {
            eglDestroySurface(win->egl_display, win->egl_surface);
            win->egl_surface = EGL_NO_SURFACE;
        }
        if (win->egl_context != EGL_NO_CONTEXT) {
            eglDestroyContext(win->egl_display, win->egl_context);
            win->egl_context = EGL_NO_CONTEXT;
            g_wl_state.live_egl_contexts.fetch_sub(1, std::memory_order_relaxed);
        }
        eglTerminate(win->egl_display);
        win->egl_display = EGL_NO_DISPLAY;
    }

    if (win->egl_window) {
        wl_egl_window_destroy(win->egl_window);
        win->egl_window = nullptr;
    }

    if (win->gles_dl) {
        dlclose(win->gles_dl);
        win->gles_dl = nullptr;
    }

    win->egl_valid = false;
    win->debug_layer_active = false;
    {
        std::lock_guard<std::mutex> lock(win->capture_mutex);
        win->last_compose_rgba.clear();
        win->last_compose_w = 0;
        win->last_compose_h = 0;
    }
}

bool wl_egl_make_current(DcompWindow* win) {
    if (!win || !win->egl_valid || win->egl_display == EGL_NO_DISPLAY ||
        win->egl_surface == EGL_NO_SURFACE || win->egl_context == EGL_NO_CONTEXT) {
        return false;
    }
    if (eglGetCurrentContext() == win->egl_context &&
        eglGetCurrentSurface(EGL_DRAW) == win->egl_surface) {
        return true;
    }
    return eglMakeCurrent(win->egl_display, win->egl_surface, win->egl_surface, win->egl_context) == EGL_TRUE;
}

static uint32_t drain_gl_errors(DcompWindow* win) {
    if (!win || !win->egl_valid || !wl_egl_make_current(win)) return 0;
    uint32_t count = 0;
    for (int i = 0; i < 32; ++i) {
        GLenum err = glGetError();
        if (err == GL_NO_ERROR) break;
        ++count;
        g_wl_state.debug_error_count.fetch_add(1, std::memory_order_relaxed);
        std::fprintf(stderr, "[dcomp_host][GL ERROR] glGetError=0x%04x\n", static_cast<unsigned>(err));
    }
    return count;
}

// ---- Runtime lifecycle & graphics C ABI exports ----

DCOMP_API uint32_t dcomp_get_abi_version(void) {
    return DCOMP_HOST_ABI_VERSION;
}

DCOMP_API DcompResult dcomp_global_init(uint32_t abi_version, uint32_t flags) {
    if (abi_version != DCOMP_HOST_ABI_VERSION) {
        return DCOMP_ERR_ABI_MISMATCH;
    }
    std::lock_guard<std::mutex> lock(g_wl_state.mutex);
    const bool want_debug = (flags & DCOMP_INIT_FLAG_DEBUG_LAYER) != 0;
    const bool want_sw = (flags & DCOMP_INIT_FLAG_PREFER_WARP) != 0;
    if (g_wl_state.init_refcount == 0) {
        g_wl_state.debug_layer_enabled.store(want_debug, std::memory_order_relaxed);
        g_wl_state.prefer_software.store(want_sw, std::memory_order_relaxed);
    } else {
        if (want_debug) g_wl_state.debug_layer_enabled.store(true, std::memory_order_relaxed);
        g_wl_state.prefer_software.store(want_sw, std::memory_order_relaxed);
    }
    ++g_wl_state.init_refcount;
    g_wl_state.initialized.store(true, std::memory_order_release);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_prewarm_d3d12_async(uint32_t flags) {
    // On Wayland/EGL, EGL display binds to the per-window wl_display; nothing heavy to prewarm here.
    (void)flags;
    return DCOMP_OK;
}

DCOMP_API void dcomp_global_shutdown(void) {
    std::lock_guard<std::mutex> lock(g_wl_state.mutex);
    if (g_wl_state.init_refcount > 0) {
        --g_wl_state.init_refcount;
    }
    if (g_wl_state.init_refcount == 0) {
        g_wl_state.initialized.store(false, std::memory_order_release);
        g_wl_state.prefer_software.store(false, std::memory_order_relaxed);
    }
}

DCOMP_API uint32_t dcomp_get_debug_error_count(void) {
    return g_wl_state.debug_error_count.load(std::memory_order_relaxed);
}

DCOMP_API void dcomp_reset_debug_error_count(void) {
    g_wl_state.debug_error_count.store(0, std::memory_order_relaxed);
}

DCOMP_API int32_t dcomp_is_dxgi_debug_available(void) {
    // On Linux Wayland, native live-object & GL debug tracking is always built-in
    return 1;
}

DCOMP_API int32_t dcomp_window_is_debug_layer_active(DcompWindow* win) {
    if (!win) return 0;
    return win->debug_layer_active ? 1 : 0;
}

DCOMP_API DcompResult dcomp_report_live_objects(uint32_t* out_live_count) {
    const uint32_t leaks =
        g_wl_state.live_windows.load(std::memory_order_relaxed) +
        g_wl_state.live_planes.load(std::memory_order_relaxed) +
        g_wl_state.live_synths.load(std::memory_order_relaxed) +
        g_wl_state.live_egl_contexts.load(std::memory_order_relaxed);
    if (leaks > 0) {
        std::fprintf(
            stderr,
            "[dcomp_host][wl][LIVE OBJECTS] windows=%u planes=%u synths=%u egl_contexts=%u\n",
            g_wl_state.live_windows.load(std::memory_order_relaxed),
            g_wl_state.live_planes.load(std::memory_order_relaxed),
            g_wl_state.live_synths.load(std::memory_order_relaxed),
            g_wl_state.live_egl_contexts.load(std::memory_order_relaxed)
        );
        std::fflush(stderr);
    }
    if (out_live_count) {
        *out_live_count = leaks;
    }
    return DCOMP_OK;
}

DCOMP_API uint32_t dcomp_window_get_backend_type(DcompWindow* win) {
    (void)win;
    return DCOMP_BACKEND_WL_EGL;
}

DCOMP_API DcompResult dcomp_window_get_d3d12_handles(DcompWindow* win, DcompD3D12Handles* out_handles) {
    (void)win;
    (void)out_handles;
    return DCOMP_ERR_INVALID_ARG;
}

DCOMP_API DcompResult dcomp_window_get_gl_handles(DcompWindow* win, DcompGLHandles* out_handles) {
    if (!win || !out_handles || out_handles->struct_size < sizeof(DcompGLHandles)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (!win->egl_valid || !win->display || !win->surface) {
        return DCOMP_ERR_D3D12;
    }
    out_handles->width_px = win->width_px;
    out_handles->height_px = win->height_px;
    out_handles->dpi_scale = win->dpi_scale;
    out_handles->is_software = win->is_software ? 1u : 0u;
    out_handles->fbo_id = 0u;
    out_handles->gl_format = GL_RGBA8; // 0x8058
    out_handles->stencil_bits = 8u;
    out_handles->sample_count = 0u;
    out_handles->reserved = 0u;
    out_handles->wl_display_ptr = ptr_to_u64(win->display);
    out_handles->wl_surface_ptr = ptr_to_u64(win->surface);
    out_handles->egl_display_ptr = ptr_to_u64(win->egl_display);
    out_handles->egl_context_ptr = ptr_to_u64(win->egl_context);
    out_handles->get_proc_ctx_ptr = ptr_to_u64(win->gles_dl);
    out_handles->get_proc_fn_ptr = ptr_to_u64(reinterpret_cast<void*>(&wl_egl_get_proc));
    return DCOMP_OK;
}

DCOMP_API uint64_t dcomp_window_get_skia_device(DcompWindow* win) {
    if (!win) return 0;
    return ptr_to_u64(win->egl_context);
}

DCOMP_API DcompResult dcomp_window_get_backbuffer(DcompWindow* win, uint32_t index, uint64_t* out_resource_ptr) {
    (void)index;
    if (!win || !out_resource_ptr) return DCOMP_ERR_INVALID_ARG;
    *out_resource_ptr = 0; // FBO 0
    return DCOMP_OK;
}

DCOMP_API uint32_t dcomp_window_get_current_backbuffer_index(DcompWindow* win) {
    (void)win;
    return 0;
}

DCOMP_API DcompResult dcomp_window_wait_for_backbuffer(DcompWindow* win, uint32_t index) {
    (void)index;
    return win ? DCOMP_OK : DCOMP_ERR_INVALID_ARG;
}

DCOMP_API DcompResult dcomp_window_prepare_backbuffer(DcompWindow* win, uint32_t index) {
    (void)index;
    if (!win || !win->egl_valid) return DCOMP_ERR_INVALID_ARG;
    if (!wl_egl_make_current(win)) {
        return DCOMP_ERR_DEVICE_LOST;
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_drain_gpu(DcompWindow* win) {
    if (!win || !win->egl_valid) return DCOMP_OK;
    if (wl_egl_make_current(win)) {
        glFinish();
    }
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_resize_swapchain(DcompWindow* win, uint32_t width_px, uint32_t height_px) {
    if (!win || !win->egl_window) {
        return DCOMP_ERR_INVALID_ARG;
    }
    const uint32_t w = std::max<uint32_t>(1u, width_px);
    const uint32_t h = std::max<uint32_t>(1u, height_px);
    win->width_px = w;
    win->height_px = h;
    win->logical_width = std::max<uint32_t>(1u, static_cast<uint32_t>(w / win->dpi_scale + 0.5f));
    win->logical_height = std::max<uint32_t>(1u, static_cast<uint32_t>(h / win->dpi_scale + 0.5f));

    wl_egl_window_resize(win->egl_window, static_cast<int>(w), static_cast<int>(h), 0, 0);
    if (win->viewport) {
        wp_viewport_set_destination(
            win->viewport,
            static_cast<int32_t>(win->logical_width),
            static_cast<int32_t>(win->logical_height)
        );
    } else {
        const int32_t int_scale = std::max<int32_t>(1, static_cast<int32_t>(win->dpi_scale + 0.5f));
        wl_surface_set_buffer_scale(win->surface, int_scale);
    }
    wl_planes_reposition_all(win);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_present_and_commit(DcompWindow* win, uint32_t sync_interval, uint32_t flags) {
    (void)flags;
    if (!win || !win->egl_valid || !win->surface) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (!wl_egl_make_current(win)) {
        return DCOMP_ERR_DEVICE_LOST;
    }

    if (win->viewport) {
        wp_viewport_set_destination(
            win->viewport,
            static_cast<int32_t>(win->logical_width),
            static_cast<int32_t>(win->logical_height)
        );
    }

    // Commit any dirty synchronized subsurfaces before parent buffer swap
    wl_planes_pre_commit(win);

    if (sync_interval > 0) {
        wl_egl_arm_frame_callback(win);
    } else {
        win->frame_ready.store(true, std::memory_order_release);
    }

    // Snapshot FBO 0 BEFORE eglSwapBuffers when debug mode or one-shot capture is active so
    // dcomp_capture_hwnd_client_bgra reads the exact presented pixels without post-swap UB.
    const bool one_shot = win->capture_armed.exchange(false, std::memory_order_relaxed);
    if (win->debug_layer || one_shot) {
        const uint32_t cw = win->width_px;
        const uint32_t ch = win->height_px;
        const uint64_t bytes64 = static_cast<uint64_t>(cw) * static_cast<uint64_t>(ch) * 4ull;
        if (cw > 0 && ch > 0 && bytes64 <= (256ull * 1024ull * 1024ull)) {
            std::vector<uint8_t> snap(static_cast<size_t>(bytes64));
            GLint prev_pack = 4;
            glGetIntegerv(GL_PACK_ALIGNMENT, &prev_pack);
            glPixelStorei(GL_PACK_ALIGNMENT, 1);
            glReadPixels(0, 0, static_cast<GLsizei>(cw), static_cast<GLsizei>(ch), GL_RGBA, GL_UNSIGNED_BYTE, snap.data());
            glPixelStorei(GL_PACK_ALIGNMENT, prev_pack);
            std::lock_guard<std::mutex> lock(win->capture_mutex);
            win->last_compose_rgba.swap(snap);
            win->last_compose_w = cw;
            win->last_compose_h = ch;
        }
    }

    if (!eglSwapBuffers(win->egl_display, win->egl_surface)) {
        EGLint err = eglGetError();
        std::fprintf(stderr, "[dcomp_host][wl] eglSwapBuffers failed: 0x%x\n", err);
        if (err == EGL_CONTEXT_LOST) {
            return DCOMP_ERR_DEVICE_LOST;
        }
        return DCOMP_ERR_DXGI;
    }

    const bool newly_mapped = !win->mapped;
    win->mapped = true;
    win->was_ever_mapped = true;
    win->planes_need_commit = false;
    win->present_count.fetch_add(1, std::memory_order_relaxed);
    if (newly_mapped && !win->pending_activation_token.empty() && win->activation_mgr) {
        xdg_activation_v1_activate(win->activation_mgr, win->pending_activation_token.c_str(), win->surface);
        win->pending_activation_token.clear();
    }
    if (newly_mapped && win->pending_minimize_after_map && win->toplevel) {
        win->pending_minimize_after_map = false;
        win->minimized = true;
        xdg_toplevel_set_minimized(win->toplevel);
        DcompEvent ev{};
        ev.type = DCOMP_EVENT_STATE_CHANGED;
        ev.i0 = DCOMP_PLACEMENT_MINIMIZED;
        wl_emit_event(win, ev);
    }
    wl_display_flush(win->display);
    drain_gl_errors(win);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_commit_visuals(DcompWindow* win) {
    if (!win || !win->surface || !win->display) {
        return DCOMP_ERR_INVALID_ARG;
    }
    wl_planes_pre_commit(win);
    wl_surface_commit(win->surface);
    wl_display_flush(win->display);
    win->planes_need_commit = false;
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_recreate_graphics(DcompWindow* win, int32_t prefer_warp) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    wl_egl_destroy(win);
    win->prefer_software = (prefer_warp != 0);
    return wl_egl_init(win);
}

DCOMP_API DcompResult dcomp_window_get_adapter_name(
    DcompWindow* win,
    uint16_t* out_utf16,
    uint32_t cap_chars,
    uint32_t* out_len_chars
) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    std::vector<uint16_t> u16 = utf8_to_utf16(win->adapter_name);
    const uint32_t len = static_cast<uint32_t>(u16.size());
    if (out_len_chars) {
        *out_len_chars = len;
    }
    if (!out_utf16 || cap_chars == 0) {
        return DCOMP_OK;
    }
    if (cap_chars < len + 1) {
        return DCOMP_ERR_BUFFER_TOO_SMALL;
    }
    if (len > 0) {
        std::memcpy(out_utf16, u16.data(), len * sizeof(uint16_t));
    }
    out_utf16[len] = 0;
    return DCOMP_OK;
}

DCOMP_API uint32_t dcomp_window_poll_debug_errors(DcompWindow* win) {
    return drain_gl_errors(win);
}

DCOMP_API uint64_t dcomp_window_get_present_count(DcompWindow* win) {
    return win ? win->present_count.load(std::memory_order_relaxed) : 0;
}

DCOMP_API DcompResult dcomp_capture_hwnd_client_bgra(
    uint64_t hwnd_u64,
    uint8_t* out_bgra,
    uint32_t cap_bytes,
    uint32_t* out_width,
    uint32_t* out_height
) {
    std::lock_guard<std::mutex> glock(g_wl_state.mutex);
    DcompWindow* win = nullptr;
    for (DcompWindow* candidate : g_wl_state.active_windows) {
        if (candidate && (ptr_to_u64(candidate->surface) == hwnd_u64 || ptr_to_u64(candidate) == hwnd_u64)) {
            win = candidate;
            break;
        }
    }
    if (!win || !win->egl_valid || win->width_px == 0 || win->height_px == 0) {
        return DCOMP_ERR_INVALID_ARG;
    }

    std::vector<uint8_t> rgba;
    uint32_t w = 0;
    uint32_t h = 0;
    {
        std::lock_guard<std::mutex> lock(win->capture_mutex);
        if (!win->last_compose_rgba.empty() && win->last_compose_w > 0 && win->last_compose_h > 0) {
            w = win->last_compose_w;
            h = win->last_compose_h;
            rgba = win->last_compose_rgba;
        }
    }

    if (rgba.empty()) {
        // Arm a one-shot snapshot on the next present if called outside debug_layer mode;
        // never call eglMakeCurrent from an arbitrary caller thread while the UI thread owns EGL.
        win->capture_armed.store(true, std::memory_order_relaxed);
        w = win->width_px;
        h = win->height_px;
        const uint64_t required64 = static_cast<uint64_t>(w) * static_cast<uint64_t>(h) * 4ull;
        if (required64 > UINT32_MAX) return DCOMP_ERR_OUT_OF_MEMORY;
        if (out_width) *out_width = w;
        if (out_height) *out_height = h;
        if (!out_bgra || cap_bytes < static_cast<uint32_t>(required64)) {
            return DCOMP_ERR_BUFFER_TOO_SMALL;
        }
        if (eglGetCurrentContext() != win->egl_context) {
            return DCOMP_ERR_NOT_FOUND;
        }
        rgba.resize(static_cast<size_t>(required64));
        GLint prev_pack = 4;
        glGetIntegerv(GL_PACK_ALIGNMENT, &prev_pack);
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        glReadPixels(0, 0, static_cast<GLsizei>(w), static_cast<GLsizei>(h), GL_RGBA, GL_UNSIGNED_BYTE, rgba.data());
        glPixelStorei(GL_PACK_ALIGNMENT, prev_pack);
    } else {
        const uint64_t required64 = static_cast<uint64_t>(w) * static_cast<uint64_t>(h) * 4ull;
        if (required64 > UINT32_MAX) return DCOMP_ERR_OUT_OF_MEMORY;
        if (out_width) *out_width = w;
        if (out_height) *out_height = h;
        if (!out_bgra || cap_bytes < static_cast<uint32_t>(required64)) {
            return DCOMP_ERR_BUFFER_TOO_SMALL;
        }
    }

    const uint32_t required = w * h * 4u;

    // Start with black opaque backdrop, composite underlays, then premultiplied Compose, then overlays
    std::memset(out_bgra, 0, required);
    for (uint32_t i = 3; i < required; i += 4) {
        out_bgra[i] = 255;
    }

    wl_planes_composite_for_capture(win, out_bgra, w, h, /*overlay_pass=*/false);

    // Composite Compose framebuffer (GL bottom-left -> top-left BGRA, premultiplied src-over)
    for (uint32_t y = 0; y < h; ++y) {
        const uint32_t src_row = (h - 1u - y) * w * 4u;
        const uint32_t dst_row = y * w * 4u;
        for (uint32_t x = 0; x < w; ++x) {
            const uint32_t si = src_row + x * 4u;
            const uint32_t di = dst_row + x * 4u;
            const uint32_t sr = rgba[si + 0];
            const uint32_t sg = rgba[si + 1];
            const uint32_t sb = rgba[si + 2];
            const uint32_t sa = rgba[si + 3];
            const uint32_t inv_a = 255u - sa;
            out_bgra[di + 0] = static_cast<uint8_t>(std::min<uint32_t>(255u, sb + (out_bgra[di + 0] * inv_a) / 255u));
            out_bgra[di + 1] = static_cast<uint8_t>(std::min<uint32_t>(255u, sg + (out_bgra[di + 1] * inv_a) / 255u));
            out_bgra[di + 2] = static_cast<uint8_t>(std::min<uint32_t>(255u, sr + (out_bgra[di + 2] * inv_a) / 255u));
            out_bgra[di + 3] = 255u;
        }
    }

    wl_planes_composite_for_capture(win, out_bgra, w, h, /*overlay_pass=*/true);
    return DCOMP_OK;
}
