#include "wl_host_internal.h"

#include <algorithm>
#include <cmath>
#include <cstddef>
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

static_assert(sizeof(DcompWindowConfig) == 56, "DcompWindowConfig must be 56 bytes");
static_assert(offsetof(DcompWindowConfig, title_utf16) == 40);
static_assert(offsetof(DcompWindowConfig, initial_placement) == 48);

static_assert(sizeof(DcompGLHandles) == 80, "DcompGLHandles must be 80 bytes");
static_assert(offsetof(DcompGLHandles, dpi_scale) == 12);
static_assert(offsetof(DcompGLHandles, wl_display_ptr) == 40);
static_assert(offsetof(DcompGLHandles, egl_context_ptr) == 56);
static_assert(offsetof(DcompGLHandles, get_proc_ctx_ptr) == 64);
static_assert(offsetof(DcompGLHandles, get_proc_fn_ptr) == 72);

static_assert(sizeof(DcompWindowPlacement) == 24, "DcompWindowPlacement must be 24 bytes");
static_assert(offsetof(DcompWindowPlacement, mode) == 20);

WlGlobalState g_wl_state;

static void (*wl_egl_get_proc(void*, const char* name))() {
    return eglGetProcAddress(name);
}

static void GL_APIENTRY wl_gl_debug_callback(
    GLenum, GLenum type, GLuint id, GLenum severity, GLsizei, const GLchar* message, const void*
) {
    if (type == GL_DEBUG_TYPE_ERROR_KHR || severity == GL_DEBUG_SEVERITY_HIGH_KHR) {
        ++g_wl_state.debug_error_count;
        std::fprintf(stderr, "[dcomp_host][GL ERROR][id=%u] %s\n", id, message ? message : "(null)");
    } else if (severity == GL_DEBUG_SEVERITY_MEDIUM_KHR) {
        std::fprintf(stderr, "[dcomp_host][GL WARN][id=%u] %s\n", id, message ? message : "(null)");
    }
}

static void frame_callback_done(void* data, wl_callback* cb, uint32_t) {
    auto* win = static_cast<DcompWindow*>(data);
    wl_callback_destroy(cb);
    win->frame_cb = nullptr;
    win->frame_ready = true;
}

static const wl_callback_listener kFrameCbListener = {
    .done = frame_callback_done,
};

// A callback still outstanding covers this frame too. Replacing it on every present would pile up callbacks in
// the compositor while the window is occluded and none of them fire.
static void arm_frame_callback(DcompWindow* win) {
    win->frame_ready = false;
    if (win->frame_cb) return;
    win->frame_cb = wl_surface_frame(win->surface);
    wl_callback_add_listener(win->frame_cb, &kFrameCbListener, win);
}

void wl_egl_cancel_frame_callback(DcompWindow* win) {
    if (win->frame_cb) {
        wl_callback_destroy(win->frame_cb);
        win->frame_cb = nullptr;
    }
    win->frame_ready = true;
}

// Mesa picks the software renderer from this variable inside eglInitialize. EGL_EXT_explicit_device is no
// alternative: Mesa's Wayland platform accepts the attribute and then ignores it.
static constexpr const char* kSoftwareEnv = "LIBGL_ALWAYS_SOFTWARE";

static bool init_display(DcompWindow* win) {
    win->egl_display = eglGetPlatformDisplay(EGL_PLATFORM_WAYLAND_KHR, win->display, nullptr);
    if (win->egl_display == EGL_NO_DISPLAY) {
        std::fprintf(stderr, "[dcomp_host][wl] eglGetPlatformDisplay(WAYLAND) failed: 0x%x\n", eglGetError());
        return false;
    }

    // Only ever replaces the value of an existing entry (see dcomp_global_init).
    const std::string saved = std::getenv(kSoftwareEnv);
    if (g_wl_state.prefer_software) setenv(kSoftwareEnv, "1", 1);
    const bool ok = eglInitialize(win->egl_display, nullptr, nullptr) == EGL_TRUE;
    if (g_wl_state.prefer_software) setenv(kSoftwareEnv, saved.c_str(), 1);
    if (!ok) {
        std::fprintf(stderr, "[dcomp_host][wl] eglInitialize failed: 0x%x\n", eglGetError());
        win->egl_display = EGL_NO_DISPLAY;
    }
    return ok;
}

static bool has_extension(const char* list, const char* name) {
    const size_t len = std::strlen(name);
    for (const char* p = list; p && (p = std::strstr(p, name)); p += len) {
        if ((p == list || p[-1] == ' ') && (p[len] == ' ' || p[len] == '\0')) return true;
    }
    return false;
}

// EGL_NV_robustness_video_memory_purge, which not every eglext.h has.
static constexpr EGLint kGenerateResetOnVideoMemoryPurge = 0x334C;

static EGLContext create_context(DcompWindow* win, bool debug, bool reset_notification, bool purge_notification) {
    EGLint attribs[9];
    int n = 0;
    attribs[n++] = EGL_CONTEXT_MAJOR_VERSION;
    attribs[n++] = 3;
    if (debug) {
        attribs[n++] = EGL_CONTEXT_OPENGL_DEBUG;
        attribs[n++] = EGL_TRUE;
    }
    if (reset_notification) {
        attribs[n++] = EGL_CONTEXT_OPENGL_RESET_NOTIFICATION_STRATEGY_EXT;
        attribs[n++] = EGL_LOSE_CONTEXT_ON_RESET_EXT;
    }
    if (purge_notification) {
        attribs[n++] = kGenerateResetOnVideoMemoryPurge;
        attribs[n++] = EGL_TRUE;
    }
    attribs[n] = EGL_NONE;
    return eglCreateContext(win->egl_display, win->egl_config, EGL_NO_CONTEXT, attribs);
}

static bool init_context_and_surface(DcompWindow* win) {
    if (!eglBindAPI(EGL_OPENGL_ES_API)) return false;
    const EGLint config_attribs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_STENCIL_SIZE, 8,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_NONE,
    };
    EGLint config_count = 0;
    if (!eglChooseConfig(win->egl_display, config_attribs, &win->egl_config, 1, &config_count) || config_count < 1) {
        return false;
    }

    const bool debug = g_wl_state.debug_layer_enabled;
    const char* extensions = eglQueryString(win->egl_display, EGL_EXTENSIONS);
    const bool reset_notification = has_extension(extensions, "EGL_EXT_create_context_robustness");
    // NVIDIA drivers that lose textures over a suspend say so only on request, as a reset.
    const bool purge_notification =
        reset_notification && has_extension(extensions, "EGL_NV_robustness_video_memory_purge");
    win->egl_context = create_context(win, debug, reset_notification, purge_notification);
    if (win->egl_context == EGL_NO_CONTEXT && (debug || reset_notification)) {
        win->egl_context = create_context(win, false, false, false);
    }
    if (win->egl_context == EGL_NO_CONTEXT) return false;
    ++g_wl_state.live_egl_contexts;

    win->egl_window = wl_egl_window_create(
        win->surface, static_cast<int>(win->width_px), static_cast<int>(win->height_px)
    );
    if (!win->egl_window) return false;
    win->egl_surface = eglCreatePlatformWindowSurface(win->egl_display, win->egl_config, win->egl_window, nullptr);
    if (win->egl_surface == EGL_NO_SURFACE) return false;
    if (!eglMakeCurrent(win->egl_display, win->egl_surface, win->egl_surface, win->egl_context)) return false;

    // Frame pacing comes from wl_surface::frame callbacks; eglSwapBuffers must never block the event loop.
    return eglSwapInterval(win->egl_display, 0) == EGL_TRUE;
}

DcompResult wl_egl_init(DcompWindow* win) {
    if (!init_display(win)) return DCOMP_ERR_D3D12;
    if (!init_context_and_surface(win)) {
        std::fprintf(stderr, "[dcomp_host][wl] EGL setup failed: 0x%x\n", eglGetError());
        wl_egl_destroy(win);
        return DCOMP_ERR_D3D12;
    }

    const auto* renderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
    win->adapter_name = renderer ? renderer : "Wayland EGL";
    win->is_software = false;
    for (const char* name : {"llvmpipe", "softpipe", "swrast"}) {
        if (strcasestr(win->adapter_name.c_str(), name)) win->is_software = true;
    }

    const char* gl_extensions = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
    if (has_extension(gl_extensions, "GL_EXT_robustness")) {
        win->get_reset_status = reinterpret_cast<PFNGLGETGRAPHICSRESETSTATUSEXTPROC>(
            eglGetProcAddress("glGetGraphicsResetStatusEXT")
        );
    } else if (has_extension(gl_extensions, "GL_KHR_robustness")) {
        win->get_reset_status = reinterpret_cast<PFNGLGETGRAPHICSRESETSTATUSEXTPROC>(
            eglGetProcAddress("glGetGraphicsResetStatusKHR")
        );
    }

    if (g_wl_state.debug_layer_enabled && has_extension(gl_extensions, "GL_KHR_debug")) {
        const auto set_debug_callback = reinterpret_cast<PFNGLDEBUGMESSAGECALLBACKKHRPROC>(
            eglGetProcAddress("glDebugMessageCallbackKHR")
        );
        glEnable(GL_DEBUG_OUTPUT_KHR);
        glEnable(GL_DEBUG_OUTPUT_SYNCHRONOUS_KHR);
        set_debug_callback(wl_gl_debug_callback, nullptr);
        win->debug_layer_active = true;
    }

    win->egl_valid = true;
    win->frame_ready = true;
    return DCOMP_OK;
}

void wl_egl_destroy(DcompWindow* win) {
    wl_egl_cancel_frame_callback(win);
    if (win->egl_display != EGL_NO_DISPLAY) {
        eglMakeCurrent(win->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (win->egl_surface != EGL_NO_SURFACE) {
            eglDestroySurface(win->egl_display, win->egl_surface);
            win->egl_surface = EGL_NO_SURFACE;
        }
        if (win->egl_context != EGL_NO_CONTEXT) {
            eglDestroyContext(win->egl_display, win->egl_context);
            win->egl_context = EGL_NO_CONTEXT;
            --g_wl_state.live_egl_contexts;
        }
        eglTerminate(win->egl_display);
        win->egl_display = EGL_NO_DISPLAY;
    }
    if (win->egl_window) {
        wl_egl_window_destroy(win->egl_window);
        win->egl_window = nullptr;
    }
    win->get_reset_status = nullptr;
    win->egl_valid = false;
    win->debug_layer_active = false;
}

static bool make_current(DcompWindow* win) {
    if (eglGetCurrentContext() == win->egl_context && eglGetCurrentSurface(EGL_DRAW) == win->egl_surface) {
        return true;
    }
    return eglMakeCurrent(win->egl_display, win->egl_surface, win->egl_surface, win->egl_context) == EGL_TRUE;
}

// ---- Runtime lifecycle & graphics C ABI exports ----

DCOMP_API uint32_t dcomp_get_abi_version(void) {
    return DCOMP_HOST_ABI_VERSION;
}

DCOMP_API DcompResult dcomp_global_init(uint32_t abi_version, uint32_t flags) {
    if (abi_version != DCOMP_HOST_ABI_VERSION) return DCOMP_ERR_ABI_MISMATCH;
    g_wl_state.debug_layer_enabled = (flags & DCOMP_INIT_FLAG_DEBUG_LAYER) != 0;
    g_wl_state.prefer_software = (flags & DCOMP_INIT_FLAG_PREFER_WARP) != 0;
    // Adding or removing an entry moves the environ array under a concurrent getenv; replacing a value is a single
    // pointer store in glibc, which never frees the old string. So the entry is added here, before the host starts
    // any thread, and stays.
    setenv(kSoftwareEnv, "0", 0);
    g_wl_state.initialized = true;
    return DCOMP_OK;
}

DCOMP_API void dcomp_global_shutdown(void) {
    g_wl_state.initialized = false;
}

DCOMP_API uint32_t dcomp_get_debug_error_count(void) {
    return g_wl_state.debug_error_count;
}

DCOMP_API void dcomp_reset_debug_error_count(void) {
    g_wl_state.debug_error_count = 0;
}

DCOMP_API int32_t dcomp_window_is_debug_layer_active(DcompWindow* win) {
    return (win && win->debug_layer_active) ? 1 : 0;
}

DCOMP_API DcompResult dcomp_report_live_objects(uint32_t* out_live_count) {
    if (!out_live_count) return DCOMP_ERR_INVALID_ARG;
    *out_live_count = g_wl_state.live_windows + g_wl_state.live_planes + g_wl_state.live_egl_contexts;
    if (*out_live_count > 0) {
        std::fprintf(
            stderr, "[dcomp_host][wl][LIVE OBJECTS] windows=%u planes=%u egl_contexts=%u\n",
            g_wl_state.live_windows, g_wl_state.live_planes, g_wl_state.live_egl_contexts
        );
    }
    return DCOMP_OK;
}

DCOMP_API uint32_t dcomp_window_get_backend_type(DcompWindow*) {
    return DCOMP_BACKEND_WL_EGL;
}

DCOMP_API DcompResult dcomp_window_get_gl_handles(DcompWindow* win, DcompGLHandles* out_handles) {
    if (!win || !out_handles || out_handles->struct_size < sizeof(DcompGLHandles)) {
        return DCOMP_ERR_INVALID_ARG;
    }
    if (!win->egl_valid) return DCOMP_ERR_D3D12;
    out_handles->width_px = win->width_px;
    out_handles->height_px = win->height_px;
    out_handles->dpi_scale = win->dpi_scale;
    out_handles->is_software = win->is_software ? 1u : 0u;
    out_handles->fbo_id = 0u;
    out_handles->gl_format = GL_RGBA8;
    out_handles->stencil_bits = 8u;
    out_handles->sample_count = 0u;
    out_handles->reserved = 0u;
    out_handles->wl_display_ptr = ptr_to_u64(win->display);
    out_handles->wl_surface_ptr = ptr_to_u64(win->surface);
    out_handles->egl_context_ptr = ptr_to_u64(win->egl_context);
    out_handles->get_proc_ctx_ptr = 0u;
    out_handles->get_proc_fn_ptr = ptr_to_u64(reinterpret_cast<void*>(&wl_egl_get_proc));
    return DCOMP_OK;
}

DCOMP_API uint32_t dcomp_window_get_current_backbuffer_index(DcompWindow*) {
    return 0;
}

DCOMP_API DcompResult dcomp_window_prepare_backbuffer(DcompWindow* win, uint32_t) {
    if (!win || !win->egl_valid) return DCOMP_ERR_INVALID_ARG;
    return make_current(win) ? DCOMP_OK : DCOMP_ERR_DEVICE_LOST;
}

DCOMP_API DcompResult dcomp_window_resize_swapchain(DcompWindow* win, uint32_t width_px, uint32_t height_px) {
    if (!win || !win->egl_window || width_px == 0 || height_px == 0) return DCOMP_ERR_INVALID_ARG;
    wl_egl_window_resize(win->egl_window, static_cast<int>(width_px), static_cast<int>(height_px), 0, 0);
    wl_planes_reposition_all(win);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_present_and_commit(DcompWindow* win, uint32_t sync_interval) {
    if (!win || !win->egl_valid) return DCOMP_ERR_INVALID_ARG;
    // Hidden, or shown but not configured yet: attaching a buffer now is a fatal protocol error. Drop the frame.
    if (!win->configured) return DCOMP_OK;
    // Everything fails once the compositor is gone. The next poll reports that; it is not a graphics failure.
    if (wl_display_get_error(win->display) != 0) return DCOMP_OK;
    if (!make_current(win)) return DCOMP_ERR_DEVICE_LOST;

    // Size mapping is set with the buffer it belongs to, so a bare commit never stretches the previous frame.
    if (win->viewport) {
        wp_viewport_set_destination(
            win->viewport, static_cast<int32_t>(win->logical_width), static_cast<int32_t>(win->logical_height)
        );
    } else {
        wl_surface_set_buffer_scale(win->surface, std::max(1, static_cast<int>(std::lround(win->dpi_scale))));
    }

    if (sync_interval > 0) {
        arm_frame_callback(win);
    } else {
        win->frame_ready = true;
    }

    wl_planes_before_parent_commit(win);
    if (!eglSwapBuffers(win->egl_display, win->egl_surface)) {
        const EGLint err = eglGetError();
        if (wl_display_get_error(win->display) != 0) return DCOMP_OK; // see above
        std::fprintf(stderr, "[dcomp_host][wl] eglSwapBuffers failed: 0x%x\n", err);
        return err == EGL_CONTEXT_LOST ? DCOMP_ERR_DEVICE_LOST : DCOMP_ERR_DXGI;
    }
    wl_planes_after_parent_commit(win);
    wl_window_on_presented(win);
    wl_display_flush(win->display);

    if (win->get_reset_status && win->get_reset_status() != GL_NO_ERROR) return DCOMP_ERR_DEVICE_LOST;
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_commit_visuals(DcompWindow* win) {
    if (!win || !win->surface) return DCOMP_ERR_INVALID_ARG;
    wl_planes_before_parent_commit(win);
    wl_surface_commit(win->surface);
    wl_planes_after_parent_commit(win);
    wl_display_flush(win->display);
    return DCOMP_OK;
}

DCOMP_API DcompResult dcomp_window_recreate_graphics(DcompWindow* win, int32_t prefer_warp) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    wl_egl_destroy(win);
    g_wl_state.prefer_software = (prefer_warp != 0);
    const DcompResult result = wl_egl_init(win);
    return wl_display_get_error(win->display) != 0 ? DCOMP_ERR_DISCONNECTED : result;
}

DCOMP_API DcompResult dcomp_window_get_adapter_name(
    DcompWindow* win,
    uint16_t* buf,
    uint32_t buf_chars,
    uint32_t* out_chars
) {
    if (!win) return DCOMP_ERR_INVALID_ARG;
    const std::vector<uint16_t> u16 = wl_utf8_to_utf16(win->adapter_name);
    const uint32_t len = static_cast<uint32_t>(u16.size());
    if (out_chars) *out_chars = len;
    if (!buf || buf_chars == 0) return DCOMP_OK;
    if (buf_chars < len + 1) return DCOMP_ERR_BUFFER_TOO_SMALL;
    std::copy(u16.begin(), u16.end(), buf);
    buf[len] = 0;
    return DCOMP_OK;
}
