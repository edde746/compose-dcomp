#pragma once

#include <stdint.h>

#ifdef _WIN32
#  ifdef DCOMP_HOST_BUILDING_DLL
#    define DCOMP_API __declspec(dllexport)
#  else
#    define DCOMP_API __declspec(dllimport)
#  endif
#else
#  define DCOMP_API __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

#define DCOMP_HOST_ABI_VERSION 5u

// Global init flags
#define DCOMP_INIT_FLAG_DEBUG_LAYER 0x00000001u
#define DCOMP_INIT_FLAG_PREFER_WARP 0x00000002u

// Modifier bitmask (matches Kotlin host constants)
#define DCOMP_MOD_SHIFT      0x0001u
#define DCOMP_MOD_CTRL       0x0002u
#define DCOMP_MOD_ALT        0x0004u
#define DCOMP_MOD_META       0x0008u
#define DCOMP_MOD_ALT_GRAPH  0x0010u
#define DCOMP_MOD_CAPS_LOCK  0x0020u
#define DCOMP_MOD_NUM_LOCK   0x0040u
#define DCOMP_MOD_SCROLL_LCK 0x0080u

// Mouse button bitmask
#define DCOMP_BTN_PRIMARY    0x0001u
#define DCOMP_BTN_SECONDARY  0x0002u
#define DCOMP_BTN_TERTIARY   0x0004u
#define DCOMP_BTN_BACK       0x0008u
#define DCOMP_BTN_FORWARD    0x0010u

// Mouse button IDs (for DCOMP_EVENT_MOUSE_BUTTON)
#define DCOMP_MOUSE_BUTTON_PRIMARY   0
#define DCOMP_MOUSE_BUTTON_SECONDARY 1
#define DCOMP_MOUSE_BUTTON_TERTIARY  2
#define DCOMP_MOUSE_BUTTON_BACK      3
#define DCOMP_MOUSE_BUTTON_FORWARD   4

// Placement / window state modes
#define DCOMP_PLACEMENT_NORMAL     0
#define DCOMP_PLACEMENT_MINIMIZED  1
#define DCOMP_PLACEMENT_MAXIMIZED  2
#define DCOMP_PLACEMENT_FULLSCREEN 3

// Key location constants (matching Compose Key.desktop.kt)
#define DCOMP_KEY_LOC_STANDARD 1
#define DCOMP_KEY_LOC_LEFT     2
#define DCOMP_KEY_LOC_RIGHT    3
#define DCOMP_KEY_LOC_NUMPAD   4

typedef enum DcompResult {
    DCOMP_OK = 0,
    DCOMP_ERR_INVALID_ARG = 1,
    DCOMP_ERR_ABI_MISMATCH = 2,
    DCOMP_ERR_WIN32 = 3,
    DCOMP_ERR_D3D12 = 4,
    DCOMP_ERR_DXGI = 5,
    DCOMP_ERR_DCOMP = 6,
    DCOMP_ERR_DEVICE_LOST = 7,
    DCOMP_ERR_OUT_OF_MEMORY = 8,
    DCOMP_ERR_BUFFER_TOO_SMALL = 9,
    DCOMP_ERR_NOT_FOUND = 10,
    // poll/wait events: the display connection is gone (Wayland: the compositor closed it or ended it over an error).
    DCOMP_ERR_DISCONNECTED = 11,
} DcompResult;

typedef enum DcompPlaneLayer {
    DCOMP_PLANE_UNDERLAY = 0,
    DCOMP_PLANE_OVERLAY  = 1,
} DcompPlaneLayer;

typedef enum DcompGraphicsBackend {
    DCOMP_BACKEND_D3D12  = 0, // Windows DirectComposition + D3D12
    DCOMP_BACKEND_WL_EGL = 1, // Linux Wayland + EGL/GLES3
} DcompGraphicsBackend;

typedef enum DcompCursorId {
    DCOMP_CURSOR_ARROW     = 0,
    DCOMP_CURSOR_IBEAM     = 1,
    DCOMP_CURSOR_HAND      = 2,
    DCOMP_CURSOR_CROSS     = 3,
    DCOMP_CURSOR_WAIT      = 4,
    DCOMP_CURSOR_SIZE_NS   = 5,
    DCOMP_CURSOR_SIZE_WE   = 6,
    DCOMP_CURSOR_SIZE_NWSE = 7,
    DCOMP_CURSOR_SIZE_NESW = 8,
    DCOMP_CURSOR_SIZE_ALL  = 9,
    DCOMP_CURSOR_NO        = 10,
    DCOMP_CURSOR_NONE      = 11,
} DcompCursorId;

typedef enum DcompResizeEdge {
    DCOMP_RESIZE_EDGE_NONE         = 0,
    DCOMP_RESIZE_EDGE_TOP          = 1,
    DCOMP_RESIZE_EDGE_BOTTOM       = 2,
    DCOMP_RESIZE_EDGE_LEFT         = 4,
    DCOMP_RESIZE_EDGE_TOP_LEFT     = 5,
    DCOMP_RESIZE_EDGE_BOTTOM_LEFT  = 6,
    DCOMP_RESIZE_EDGE_RIGHT        = 8,
    DCOMP_RESIZE_EDGE_TOP_RIGHT    = 9,
    DCOMP_RESIZE_EDGE_BOTTOM_RIGHT = 10,
} DcompResizeEdge;

typedef enum DcompDecorationMode {
    DCOMP_DECORATION_NONE        = 0,
    DCOMP_DECORATION_SERVER_SIDE = 1,
    DCOMP_DECORATION_CLIENT_SIDE = 2,
} DcompDecorationMode;

typedef enum DcompSystemTheme {
    DCOMP_SYSTEM_THEME_UNKNOWN = 0,
    DCOMP_SYSTEM_THEME_LIGHT   = 1,
    DCOMP_SYSTEM_THEME_DARK    = 2,
} DcompSystemTheme;

// Which of a window's icons dcomp_window_set_icon_bgra_sized replaces.
// Windows: the HWND's two icon slots, WM_SETICON's ICON_SMALL (shown in the title bar; SM_CXSMICON, 16 px at 100 %)
// and ICON_BIG (the taskbar button and Alt+Tab; SM_CXICON, 32 px at 100 %). The image is used at its own size: the shell
// decides where each slot shows and scales it to the size it needs. BOTH sets the two slots from one image.
// Wayland: a toplevel has one icon, set through xdg_toplevel_icon_v1 when the compositor offers
// xdg_toplevel_icon_manager_v1 (otherwise every call succeeds and changes nothing): SMALL leaves it alone, BIG and BOTH
// replace it. A non-square image is centred in a transparent square buffer, as the protocol takes square buffers only.
typedef enum DcompIconSize {
    DCOMP_ICON_SIZE_BOTH  = 0,
    DCOMP_ICON_SIZE_SMALL = 1,
    DCOMP_ICON_SIZE_BIG   = 2,
} DcompIconSize;

typedef enum DcompImeContentPurpose {
    DCOMP_IME_PURPOSE_NORMAL   = 0,
    DCOMP_IME_PURPOSE_PASSWORD = 1,
    DCOMP_IME_PURPOSE_NUMBER   = 2,
    DCOMP_IME_PURPOSE_EMAIL    = 3,
    DCOMP_IME_PURPOSE_URL      = 4,
    DCOMP_IME_PURPOSE_PHONE    = 5,
} DcompImeContentPurpose;

// Flags for DcompImeUpdate (one atomic IME edit batch delivered on the UI thread)
#define DCOMP_IME_FLAG_CLEAR_PREEDIT     0x0001u // clear/cancel active preedit before applying delete/commit/new preedit
#define DCOMP_IME_FLAG_DELETE_SURROUND   0x0002u // delete_before_u16 / delete_after_u16 around selection
#define DCOMP_IME_FLAG_COMMIT            0x0004u // commit_utf16 replaces active composition or selection
#define DCOMP_IME_FLAG_PREEDIT           0x0008u // set new preedit_utf16
#define DCOMP_IME_FLAG_PREEDIT_CURSOR    0x0010u // preedit_cursor_start/end valid (may be set alone for cursor-only update)

// Flags for DcompImeState (editor session state pushed to native IME)
#define DCOMP_IME_STATE_ENABLED          0x0001u // editor session is active
#define DCOMP_IME_STATE_HAS_CURSOR_RECT  0x0002u // cursor_x/y/w/h_px are valid
#define DCOMP_IME_STATE_HAS_SURROUNDING  0x0004u // surrounding text is valid (never set for Password fields)
#define DCOMP_IME_STATE_FROM_IME         0x0008u // text/selection change originated from an IME edit (Wayland INPUT_METHOD)

typedef enum DcompEventType {
    DCOMP_EVENT_NONE               = 0,
    DCOMP_EVENT_CLOSE_REQUESTED    = 1,
    DCOMP_EVENT_RESIZED            = 2,
    DCOMP_EVENT_DPI_CHANGED        = 3,
    DCOMP_EVENT_FOCUS_CHANGED      = 4,
    DCOMP_EVENT_STATE_CHANGED      = 5,
    // The colour schemes or the double-click settings changed. i0: the apps' theme (dcomp_get_system_theme),
    // i1: the shell's theme (dcomp_get_shell_theme), both DcompSystemTheme; on Wayland the two are equal.
    DCOMP_EVENT_THEME_CHANGED      = 6,
    DCOMP_EVENT_DECORATION_CHANGED = 7,
    DCOMP_EVENT_MOUSE_MOVE         = 10,
    DCOMP_EVENT_MOUSE_LEAVE        = 11,
    DCOMP_EVENT_MOUSE_BUTTON       = 12,
    DCOMP_EVENT_MOUSE_WHEEL        = 13,
    DCOMP_EVENT_KEY                = 14,
    DCOMP_EVENT_CHAR               = 15,
    DCOMP_EVENT_POINTER_TOUCH      = 16,
    DCOMP_EVENT_POINTER_CANCEL     = 17,
    DCOMP_EVENT_WAKE               = 20,
    DCOMP_EVENT_ENTER_SIZE_MOVE    = 21,
    DCOMP_EVENT_EXIT_SIZE_MOVE     = 22,
    // Windows: WM_ENDSESSION(TRUE), the session ends (logoff, shutdown, restart). Sent synchronously; the process may
    // be terminated as soon as the callback returns.
    DCOMP_EVENT_SESSION_ENDING     = 23,
} DcompEventType;

typedef struct DcompWindow DcompWindow;
typedef struct DcompPlane  DcompPlane;
typedef struct DcompSyntheticUnderlay DcompSyntheticUnderlay;

// Fixed-size flat event struct (64 bytes, 8-byte aligned) for zero-allocation FFM upcalls.
typedef struct DcompEvent {
    uint32_t type;          // offset 0  (DcompEventType)
    uint32_t modifiers;     // offset 4  (DCOMP_MOD_*)
    uint32_t buttons_mask;  // offset 8  (DCOMP_BTN_*)
    int32_t  i0;            // offset 12 (width / button / vk / focused / placement / pointer_id / apps' theme)
    int32_t  i1;            // offset 16 (height / down / scancode / touch_phase[1=down,2=move,3=up,4=cancel] / scroll_lines / shell's theme)
    int32_t  i2;            // offset 20 (key_location / codepoint / dpi_x)
    int32_t  i3;            // offset 24 (is_down / dpi_y)
    uint32_t flags;         // offset 28 (key: bit0=repeat, bit1=extended; cancel: bit0=touch, bit1=mouse)
    float    f0;            // offset 32 (x / dpi_scale)
    float    f1;            // offset 36 (y)
    float    f2;            // offset 40 (scroll_dx / pressure)
    float    f3;            // offset 44 (scroll_dy)
    uint64_t timestamp_ms;  // offset 48
    uint64_t reserved;      // offset 56 (key-down: low 32 bits = typed Unicode codepoint, 0 if none)
} DcompEvent;

typedef struct DcompWindowPlacement {
    uint32_t struct_size;
    int32_t  x;
    int32_t  y;
    int32_t  width;
    int32_t  height;
    int32_t  mode; // DCOMP_PLACEMENT_*
} DcompWindowPlacement;

typedef struct DcompWindowConfig {
    uint32_t struct_size;
    uint32_t width_dp;       // logical width at window DPI
    uint32_t height_dp;      // logical height at window DPI
    int32_t  x;              // CW_USEDEFAULT if INT32_MIN
    int32_t  y;              // CW_USEDEFAULT if INT32_MIN
    int32_t  resizable;      // 1 = resizable, 0 = fixed
    int32_t  decorated;      // 1 = standard titlebar/frame, 0 = borderless popup
    int32_t  visible;        // 1 = show immediately on create, 0 = keep hidden until dcomp_window_show
    int32_t  dark_titlebar;  // 1 = DWMWA_USE_IMMERSIVE_DARK_MODE
    int32_t  always_on_top;  // 1 = WS_EX_TOPMOST
    int32_t  prefer_warp;    // 1 = force WARP software D3D12 adapter
    int32_t  debug_layer;    // 1 = enable D3D12 debug layer & info queue
    const uint16_t* title_utf16;                  // offset 48
    const DcompWindowPlacement* initial_placement; // offset 56 (optional; applied before graphics init)
} DcompWindowConfig;

typedef struct DcompD3D12Handles {
    uint32_t struct_size;
    uint32_t buffer_count;
    uint32_t dxgi_format;
    uint32_t is_warp;
    uint32_t width_px;
    uint32_t height_px;
    float    dpi_scale;
    uint32_t reserved;
    uint64_t adapter_ptr;       // IDXGIAdapter1* (borrowed)
    uint64_t device_ptr;        // ID3D12Device* (borrowed, unwrapped for external renderers)
    uint64_t command_queue_ptr; // ID3D12CommandQueue* (borrowed)
} DcompD3D12Handles;

typedef struct DcompGLHandles {
    uint32_t struct_size;       // offset 0 (88 bytes)
    uint32_t width_px;          // offset 4
    uint32_t height_px;         // offset 8
    float    dpi_scale;         // offset 12
    uint32_t is_software;       // offset 16
    uint32_t fbo_id;            // offset 20 (0 = default EGL window surface)
    uint32_t gl_format;         // offset 24 (0x8058 = GL_RGBA8)
    uint32_t stencil_bits;      // offset 28 (8)
    uint32_t sample_count;      // offset 32 (0 or 1)
    uint32_t reserved;          // offset 36
    uint64_t wl_display_ptr;    // offset 40 (struct wl_display*, borrowed)
    uint64_t wl_surface_ptr;    // offset 48 (struct wl_surface*, borrowed)
    uint64_t egl_display_ptr;   // offset 56 (EGLDisplay, borrowed)
    uint64_t egl_context_ptr;   // offset 64 (EGLContext, borrowed)
    uint64_t get_proc_ctx_ptr;  // offset 72 (void* ctx for GrGLMakeAssembledInterface)
    uint64_t get_proc_fn_ptr;   // offset 80 (void* (*)(void*, const char*))
} DcompGLHandles;

typedef struct DcompImeUpdate {
    uint32_t        struct_size;          // offset 0  (64 bytes)
    uint32_t        flags;                // offset 4  (DCOMP_IME_FLAG_*)
    uint64_t        session_id;           // offset 8  (editor session ID that produced this batch)
    const uint16_t* commit_utf16;         // offset 16 (may be NULL when commit_len == 0)
    uint32_t        commit_len;           // offset 24 (UTF-16 code units)
    uint32_t        delete_before_u16;    // offset 28 (UTF-16 code units before selection min)
    const uint16_t* preedit_utf16;        // offset 32 (may be NULL when preedit_len == 0)
    uint32_t        preedit_len;          // offset 40 (UTF-16 code units)
    uint32_t        delete_after_u16;     // offset 44 (UTF-16 code units after selection max)
    int32_t         preedit_cursor_start; // offset 48 (UTF-16 offset in preedit, -1 if hidden/end)
    int32_t         preedit_cursor_end;   // offset 52 (UTF-16 offset in preedit, -1 if hidden/end)
    uint64_t        reserved;             // offset 56
} DcompImeUpdate;

typedef struct DcompImeState {
    uint32_t        struct_size;          // offset 0  (56 bytes)
    uint32_t        flags;                // offset 4  (DCOMP_IME_STATE_*)
    uint64_t        session_id;           // offset 8  (monotonic non-zero editor session ID; 0 when disabled)
    int32_t         purpose;              // offset 16 (DcompImeContentPurpose)
    int32_t         cursor_x_px;          // offset 20
    int32_t         cursor_y_px;          // offset 24
    int32_t         cursor_w_px;          // offset 28
    int32_t         cursor_h_px;          // offset 32
    int32_t         surrounding_cursor;   // offset 36 (UTF-16 offset in surrounding_utf16)
    int32_t         surrounding_anchor;   // offset 40 (UTF-16 offset in surrounding_utf16)
    uint32_t        surrounding_len;      // offset 44 (UTF-16 code units; 0 if empty or secure)
    const uint16_t* surrounding_utf16;    // offset 48 (NULL if len == 0 or secure)
} DcompImeState;

typedef void (*DcompEventCallback)(void* user_data, const DcompEvent* event);
typedef void (*DcompSyncResizeCallback)(void* user_data, uint32_t width_px, uint32_t height_px, float dpi_scale);
typedef void (*DcompImeCallback)(void* user_data, const DcompImeUpdate* update);

// Runtime lifecycle
DCOMP_API uint32_t    dcomp_get_abi_version(void);
DCOMP_API DcompResult dcomp_global_init(uint32_t abi_version, uint32_t flags);
DCOMP_API DcompResult dcomp_prewarm_d3d12_async(uint32_t flags);
DCOMP_API void        dcomp_global_shutdown(void);
DCOMP_API DcompResult dcomp_report_live_objects(uint32_t* out_live_count);
DCOMP_API uint32_t    dcomp_get_debug_error_count(void);
DCOMP_API void        dcomp_reset_debug_error_count(void);
DCOMP_API int32_t     dcomp_is_dxgi_debug_available(void);

// Window creation & teardown
DCOMP_API DcompResult dcomp_window_create(const DcompWindowConfig* cfg, DcompWindow** out_win);
DCOMP_API void        dcomp_window_destroy(DcompWindow* win);
DCOMP_API void        dcomp_window_show(DcompWindow* win, int32_t visible);
DCOMP_API void        dcomp_window_set_callbacks(
    DcompWindow* win,
    DcompEventCallback on_event,
    DcompSyncResizeCallback on_sync_resize,
    void* user_data
);

// Event loop & frame pacing
DCOMP_API DcompResult dcomp_window_poll_events(DcompWindow* win, int32_t* out_quit);
DCOMP_API DcompResult dcomp_window_wait_events(
    DcompWindow* win,
    uint32_t timeout_ms,
    int32_t wait_for_frame_latency,
    int32_t* out_frame_ready
);
DCOMP_API void        dcomp_window_wake(DcompWindow* win);

// D3D12 / DXGI / DirectComposition & Wayland / EGL graphics interop
DCOMP_API uint32_t    dcomp_window_get_backend_type(DcompWindow* win);
DCOMP_API DcompResult dcomp_window_get_d3d12_handles(DcompWindow* win, DcompD3D12Handles* out_handles);
DCOMP_API DcompResult dcomp_window_get_gl_handles(DcompWindow* win, DcompGLHandles* out_handles);
DCOMP_API uint64_t    dcomp_window_get_skia_device(DcompWindow* win);
DCOMP_API DcompResult dcomp_window_get_backbuffer(DcompWindow* win, uint32_t index, uint64_t* out_resource_ptr);
DCOMP_API uint32_t    dcomp_window_get_current_backbuffer_index(DcompWindow* win);
DCOMP_API DcompResult dcomp_window_wait_for_backbuffer(DcompWindow* win, uint32_t index);
DCOMP_API DcompResult dcomp_window_prepare_backbuffer(DcompWindow* win, uint32_t index);
DCOMP_API DcompResult dcomp_window_drain_gpu(DcompWindow* win);
DCOMP_API DcompResult dcomp_window_resize_swapchain(DcompWindow* win, uint32_t width_px, uint32_t height_px);
DCOMP_API DcompResult dcomp_window_present_and_commit(DcompWindow* win, uint32_t sync_interval, uint32_t flags);
DCOMP_API DcompResult dcomp_window_commit_visuals(DcompWindow* win);
DCOMP_API DcompResult dcomp_window_recreate_graphics(DcompWindow* win, int32_t prefer_warp);
DCOMP_API DcompResult dcomp_window_get_adapter_name(DcompWindow* win, uint16_t* buf, uint32_t buf_chars, uint32_t* out_chars);
DCOMP_API uint32_t    dcomp_window_poll_debug_errors(DcompWindow* win);
DCOMP_API uint64_t    dcomp_window_get_present_count(DcompWindow* win);
DCOMP_API int32_t     dcomp_window_is_debug_layer_active(DcompWindow* win);

// Underlay / Overlay Visual Planes
DCOMP_API DcompResult dcomp_plane_create(DcompWindow* win, int32_t layer, int32_t z_order, DcompPlane** out_plane);
DCOMP_API void        dcomp_plane_destroy(DcompPlane* plane);
DCOMP_API DcompResult dcomp_plane_set_content_swapchain(DcompPlane* plane, uint64_t idxgi_swapchain_ptr);
DCOMP_API DcompResult dcomp_plane_set_content_visual(DcompPlane* plane, uint64_t idcomp_visual_ptr);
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
);
DCOMP_API DcompResult dcomp_plane_set_visible(DcompPlane* plane, int32_t visible);
DCOMP_API uint64_t    dcomp_plane_get_native_visual(DcompPlane* plane);

// Desktop window properties, cursor, clipboard, shell URI
DCOMP_API void        dcomp_window_set_title(DcompWindow* win, const uint16_t* utf16_title);
DCOMP_API void        dcomp_window_set_app_id(DcompWindow* win, const uint16_t* utf16_app_id);
DCOMP_API void        dcomp_window_set_cursor(DcompWindow* win, int32_t cursor_id);
DCOMP_API void        dcomp_window_set_placement_mode(DcompWindow* win, int32_t mode);
DCOMP_API void        dcomp_window_set_always_on_top(DcompWindow* win, int32_t enabled);
DCOMP_API void        dcomp_window_set_min_max_size(DcompWindow* win, uint32_t min_w, uint32_t min_h, uint32_t max_w, uint32_t max_h);
DCOMP_API void        dcomp_window_set_dark_titlebar(DcompWindow* win, int32_t enabled);
DCOMP_API DcompResult dcomp_window_set_icon_bgra(DcompWindow* win, const uint8_t* bgra_pixels, uint32_t width, uint32_t height);
// [size] is a DcompIconSize; dcomp_window_set_icon_bgra is this with DCOMP_ICON_SIZE_BOTH.
DCOMP_API DcompResult dcomp_window_set_icon_bgra_sized(DcompWindow* win, int32_t size, const uint8_t* bgra_pixels, uint32_t width, uint32_t height);
DCOMP_API DcompResult dcomp_window_get_placement(DcompWindow* win, DcompWindowPlacement* out_placement);
DCOMP_API DcompResult dcomp_window_set_placement(DcompWindow* win, const DcompWindowPlacement* placement);
DCOMP_API DcompResult dcomp_window_set_bounds_px(DcompWindow* win, int32_t x, int32_t y, uint32_t width_px, uint32_t height_px);
DCOMP_API DcompResult dcomp_window_get_client_rect_screen(DcompWindow* win, int32_t* out_left, int32_t* out_top, int32_t* out_right, int32_t* out_bottom);
DCOMP_API DcompResult dcomp_clipboard_get_text(DcompWindow* win, uint16_t* buf, uint32_t buf_chars, uint32_t* out_chars);
DCOMP_API DcompResult dcomp_clipboard_set_text(DcompWindow* win, const uint16_t* utf16_text, uint32_t chars);
DCOMP_API DcompResult dcomp_open_uri(const uint16_t* utf16_uri);
DCOMP_API uint64_t    dcomp_window_get_hwnd(DcompWindow* win);
DCOMP_API uint32_t    dcomp_get_wheel_scroll_lines(void);
DCOMP_API int32_t     dcomp_window_bring_to_front(DcompWindow* win, const uint16_t* activation_token_utf16);
DCOMP_API int32_t     dcomp_window_get_decoration_mode(DcompWindow* win);
DCOMP_API int32_t     dcomp_window_is_configured(DcompWindow* win);
// The press (touch contact id, or DCOMP_MOUSE_BUTTON_*) the host accepted: begin_move/begin_resize/
// show_window_menu use its input serial on Wayland. No-op on Windows.
DCOMP_API void        dcomp_window_set_active_gesture(DcompWindow* win, int32_t is_touch, int32_t id);
DCOMP_API void        dcomp_window_begin_move(DcompWindow* win);
DCOMP_API void        dcomp_window_begin_resize(DcompWindow* win, int32_t edge);
DCOMP_API void        dcomp_window_show_window_menu(DcompWindow* win, int32_t x_px, int32_t y_px);
DCOMP_API int32_t     dcomp_get_system_theme(void);
// The OS shell's own colour scheme (DcompSystemTheme): on Windows the taskbar's and Start's (Personalize's
// SystemUsesLightTheme), which can differ from the apps' (AppsUseLightTheme, dcomp_get_system_theme); on Linux the same
// as dcomp_get_system_theme. DCOMP_EVENT_THEME_CHANGED carries it in i1.
DCOMP_API int32_t     dcomp_get_shell_theme(void);
DCOMP_API uint32_t    dcomp_get_double_click_time_ms(void);
DCOMP_API void        dcomp_window_get_double_click_size_px(DcompWindow* win, uint32_t* out_w_px, uint32_t* out_h_px);

// Native IME (Windows IMM32 / Wayland zwp_text_input_v3) for CJK & dead-key composition
DCOMP_API void        dcomp_window_set_ime_callback(DcompWindow* win, DcompImeCallback on_ime, void* user_data);
DCOMP_API void        dcomp_window_set_ime_state(DcompWindow* win, const DcompImeState* state);
DCOMP_API void        dcomp_window_reset_ime(DcompWindow* win, uint64_t session_id);

// Synthetic D3D12/DXGI underlay producer (for sample & verification harness). Its GPU work (recording, Present,
// ResizeBuffers, waiting for its queue) runs on a thread of its own; no call waits for the GPU or DWM without a bound.
// - render_frame asks for a frame and returns at once: DCOMP_OK means the request was taken, not that a frame was
//   presented. A frame that can't be presented yet (on WARP, while the window is hidden or minimized) is replaced by the next
//   one asked for; get_present_count counts successful DXGI present submissions.
// - resize waits 100 ms at most for the new size; past that the surface applies the latest size itself once its
//   earlier frames have run, and presents its latest frame at that size, with no further call.
// - destroy returns at once; the surface releases its objects once its queue ran everything submitted (or the device
//   is lost). No call on the surface may run concurrently with destroy, or follow it. While 4 destroyed surfaces
//   in the whole library still have work in flight (in a DXGI call, or submitted to a queue that hasn't run it),
//   create fails with DCOMP_ERR_OUT_OF_MEMORY: capacity pressure, not necessarily an allocation failure, even on another
//   window's healthy device. It limits new surfaces only: surfaces live already can exceed it once destroyed. Each surface's thread holds a reference
//   to this library until it ends, so unloading the library after destroy unloads it only once those threads end.
// - An error the surface's thread hit is returned by the next render_frame or resize; DCOMP_ERR_DEVICE_LOST (or a
//   swap chain left without buffers) by every call after it.
DCOMP_API DcompResult dcomp_synth_underlay_create(DcompWindow* win, uint32_t width, uint32_t height, DcompSyntheticUnderlay** out_synth);
DCOMP_API void        dcomp_synth_underlay_destroy(DcompSyntheticUnderlay* synth);
DCOMP_API uint64_t    dcomp_synth_underlay_get_swapchain(DcompSyntheticUnderlay* synth);
DCOMP_API DcompResult dcomp_synth_underlay_resize(DcompSyntheticUnderlay* synth, uint32_t width, uint32_t height);
DCOMP_API DcompResult dcomp_synth_underlay_render_frame(DcompSyntheticUnderlay* synth, float phase_seconds);
DCOMP_API uint64_t    dcomp_synth_underlay_get_present_count(DcompSyntheticUnderlay* synth);

// Screen-rect DWM capture helper (for automated visual verification harness; captures DWM-composited client rect as BGRA8)
DCOMP_API DcompResult dcomp_capture_hwnd_client_bgra(
    uint64_t hwnd,
    uint8_t* out_bgra,
    uint32_t buf_bytes,
    uint32_t* out_width,
    uint32_t* out_height
);

#ifdef __cplusplus
}
#endif
