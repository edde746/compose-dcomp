#pragma once

#include "dcomp_host.h"
#include "wl_keymap.h"
#include "wl_plane_geometry.h"

#include <wayland-client.h>
#include <wayland-cursor.h>
#include <wayland-egl.h>
#include <xkbcommon/xkbcommon.h>
#include <xkbcommon/xkbcommon-compose.h>

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#include "xdg-shell-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "fractional-scale-v1-client-protocol.h"
#include "cursor-shape-v1-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"
#include "xdg-activation-v1-client-protocol.h"
#include "text-input-unstable-v3-client-protocol.h"
#include "wl_ime_utf.h"
#include "wl_ime_state.h"
#if DCOMP_HAS_XDG_TOPLEVEL_ICON
#include "xdg-toplevel-icon-v1-client-protocol.h"
#endif

#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <unordered_map>
#include <vector>

constexpr uint32_t kWlMaxIconDimension = 4096;

struct WlTouchContact {
    float x_px{0.0f};
    float y_px{0.0f};
    uint32_t serial{0};
};

struct WlShmBuffer {
    wl_buffer* buffer{nullptr};
    void* data{nullptr}; // premultiplied ARGB8888, tightly packed
    size_t size_bytes{0};
};

// Touched on the UI thread only, except the GL debug callback's error counter.
struct WlGlobalState {
    bool initialized{false};
    bool debug_layer_enabled{false};
    bool prefer_software{false};
    std::atomic<uint32_t> debug_error_count{0};
    uint32_t live_windows{0};
    uint32_t live_planes{0};
    uint32_t live_egl_contexts{0};
};

extern WlGlobalState g_wl_state;

inline uint64_t ptr_to_u64(const void* ptr) {
    return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(ptr));
}

template <typename T>
inline T* u64_to_ptr(uint64_t val) {
    return reinterpret_cast<T*>(static_cast<uintptr_t>(val));
}

uint64_t wl_now_ms();

bool wl_shm_create_buffer(wl_shm* shm, uint32_t width, uint32_t height, WlShmBuffer& out);
void wl_shm_destroy_buffer(WlShmBuffer& buf);

// window surface -> container (host-owned, transparent 1x1) -> content (renderer-owned).
// The host maps, moves and stacks the container; only the external renderer attaches to or commits the content.
struct DcompPlane {
    DcompWindow* owner{nullptr}; // null once the window is destroyed
    DcompPlaneLayer layer{DCOMP_PLANE_UNDERLAY};
    int32_t z_order{0};
    bool visible{true};
    bool has_bounds{false};
    WlPlaneRect bounds;
    WlPlaneRect clip;
    uint32_t content_w{0};
    uint32_t content_h{0};
    WlPlaneGeometry applied;
    bool awaiting_parent_commit{false}; // both subsurfaces are synchronized until the next window commit

    wl_surface* container{nullptr};
    wl_subsurface* container_subsurface{nullptr};
    wl_surface* content{nullptr};
    wl_subsurface* content_subsurface{nullptr};
    wp_viewport* content_viewport{nullptr};
};

struct WlOutputInfo {
    uint32_t name{0};
    wl_output* output{nullptr};
    int32_t scale{1};
    bool entered{false};
};

// Clipboard text still being drained by a receiver that reads slower than we write.
struct WlClipboardWrite {
    int fd{-1};
    std::shared_ptr<const std::string> text;
    size_t offset{0};
};

struct WlPortalMonitor;

struct DcompWindow {
    // Wayland core objects
    wl_display* display{nullptr};
    wl_registry* registry{nullptr};
    wl_compositor* compositor{nullptr};
    wl_subcompositor* subcompositor{nullptr};
    wl_shm* shm{nullptr};
    wl_seat* seat{nullptr};
    uint32_t seat_name{0};
    wl_data_device_manager* data_device_manager{nullptr};
    wl_data_device* data_device{nullptr};
    xdg_wm_base* xdg_wm_base_obj{nullptr};
    wp_viewporter* viewporter{nullptr};
    wp_fractional_scale_manager_v1* fractional_scale_mgr{nullptr};
    wp_cursor_shape_manager_v1* cursor_shape_mgr{nullptr};
    zxdg_decoration_manager_v1* decoration_mgr{nullptr};
    xdg_activation_v1* activation_mgr{nullptr};
    zwp_text_input_manager_v3* text_input_mgr{nullptr};
    zwp_text_input_v3* text_input{nullptr};
    std::vector<xdg_activation_token_v1*> pending_activation_tokens;
    WlPortalMonitor* portal{nullptr};
#if DCOMP_HAS_XDG_TOPLEVEL_ICON
    xdg_toplevel_icon_manager_v1* icon_mgr{nullptr};
    xdg_toplevel_icon_v1* current_icon{nullptr};
    WlShmBuffer icon_buffer{};
#endif

    // Window surface & shell
    wl_surface* surface{nullptr};
    wp_viewport* viewport{nullptr};
    wp_fractional_scale_v1* fractional_scale{nullptr};
    xdg_surface* xdg_surf{nullptr};
    xdg_toplevel* toplevel{nullptr};
    zxdg_toplevel_decoration_v1* decoration{nullptr};
    wl_callback* frame_cb{nullptr};

    std::vector<WlOutputInfo> outputs;

    // Input devices
    wl_pointer* pointer{nullptr};
    wl_keyboard* keyboard{nullptr};
    wl_touch* touch{nullptr};
    wp_cursor_shape_device_v1* cursor_shape_dev{nullptr};
    wl_cursor_theme* cursor_theme{nullptr};
    int32_t cursor_theme_scale{1};
    wl_surface* cursor_surface{nullptr};
    uint32_t pointer_enter_serial{0};
    uint32_t last_input_serial{0};
    // Serials of the held mouse buttons, by DCOMP_MOUSE_BUTTON_* (0 = up).
    uint32_t button_serials[DCOMP_MOUSE_BUTTON_FORWARD + 1]{};
    // The held press the host accepted last (0 = none); move/resize/menu requests use its serial. A press the host
    // drops, because another pointer source owns the scene, must not take the serial from a title drag.
    uint32_t press_serial{0};
    bool press_is_touch{false};
    int32_t press_id{0};

    // XKB keyboard & dead-key compose state
    xkb_context* xkb_ctx{nullptr};
    xkb_keymap* xkb_km{nullptr};
    xkb_state* xkb_st{nullptr};
    xkb_compose_table* xkb_compose_tbl{nullptr};
    xkb_compose_state* xkb_compose_st{nullptr};
    std::unordered_map<uint32_t, WlPressedKey> pressed_keys;
    int32_t repeat_rate{25};
    int32_t repeat_delay_ms{400};
    uint32_t repeat_key{0};
    uint64_t next_repeat_ms{0};

    // Clipboard: preferred text MIME per live offer (empty = no text) and the current offer's fetched text
    std::unordered_map<wl_data_offer*, std::string> offer_mimes;
    wl_data_offer* selection_offer{nullptr};
    std::vector<uint16_t> selection_utf16;
    bool selection_fetched{false};
    wl_data_source* owned_selection_source{nullptr};
    std::string owned_mime; // offered with our own selections, to recognise them when the compositor announces them
    bool selection_is_own{false}; // set optimistically by set_text; every selection event decides it anew
    std::shared_ptr<const std::string> owned_clipboard_utf8;
    std::vector<WlClipboardWrite> clipboard_writes;

    // Wakeup pipe / eventfd for cross-thread dcomp_window_wake()
    int wake_fd{-1};
    std::atomic<bool> wake_pending{false};

    // Window geometry. Logical size and scale120 are authoritative; *_px and dpi_scale are derived.
    uint32_t logical_width{1};
    uint32_t logical_height{1};
    uint32_t normal_logical_w{1}; // restore size; equals logical_* while in normal mode
    uint32_t normal_logical_h{1};
    bool normal_size_requested{false}; // host set the restore size while maximized/fullscreen: overrides the compositor's
    bool scale_known{false}; // scale120 came from the compositor for this surface, not from a guess
    uint32_t initial_w{0}; // size the host asked for before scale_known, not held to the limits; 0 = none
    uint32_t initial_h{0};
    bool initial_in_px{false}; // else in dp
    uint32_t provisional_w{0}; // logical size shown under the guess, which a late configure may repeat; 0 = none
    uint32_t provisional_h{0};
    bool changing_scale{false};
    uint32_t scale120{120};
    uint32_t width_px{1};
    uint32_t height_px{1};
    float dpi_scale{1.0f};
    uint32_t min_width_px{0};
    uint32_t min_height_px{0};
    uint32_t max_width_px{0};
    uint32_t max_height_px{0};

    // Window state
    bool configured{false};
    bool mapped{false};
    bool resizable{true};
    bool decorated{true};
    bool maximized{false};
    bool fullscreen{false};
    bool minimized{false};
    bool pending_minimize_after_map{false};
    int32_t desired_mode{DCOMP_PLACEMENT_NORMAL}; // re-applied on remap; follows compositor-confirmed changes
    int32_t decoration_mode{DCOMP_DECORATION_NONE};
    int32_t pending_decoration_mode{DCOMP_DECORATION_NONE};
    std::string pending_activation_token;
    bool debug_layer_active{false};
    bool is_software{false};
    bool focused{false};
    bool pointer_inside{false};
    int32_t cursor_id{DCOMP_CURSOR_ARROW};
    std::string title_utf8;
    std::string app_id_utf8{"dev.composedcomp"};

    // Pending xdg_toplevel::configure state applied on xdg_surface::configure
    int32_t pending_w{0};
    int32_t pending_h{0};
    bool pending_maximized{false};
    bool pending_fullscreen{false};
    bool pending_tiled{false};
    bool pending_activated{false};

    // Pointer / modifier tracking
    uint32_t modifiers{0};
    uint32_t active_mouse_buttons{0};
    float pointer_x_px{0.0f};
    float pointer_y_px{0.0f};
    // Scroll accumulated until wl_pointer.frame, indexed by wl_pointer_axis (0 = vertical, 1 = horizontal)
    float axis_value[2]{};
    int32_t axis_v120[2]{};
    uint32_t axis_source{WL_POINTER_AXIS_SOURCE_WHEEL};
    uint32_t axis_time_ms{0};
    std::unordered_map<int32_t, WlTouchContact> active_touches;

    // Frame pacing
    bool frame_ready{true};

    // EGL / GLES 3.0 graphics state
    wl_egl_window* egl_window{nullptr};
    EGLDisplay egl_display{EGL_NO_DISPLAY};
    EGLConfig egl_config{nullptr};
    EGLContext egl_context{EGL_NO_CONTEXT};
    EGLSurface egl_surface{EGL_NO_SURFACE};
    PFNGLGETGRAPHICSRESETSTATUSEXTPROC get_reset_status{nullptr};
    std::string adapter_name;
    bool egl_valid{false};

    // Callbacks
    DcompEventCallback on_event{nullptr};
    void* user_data{nullptr};
    DcompImeCallback on_ime{nullptr};
    void* ime_user_data{nullptr};

    // Wayland zwp_text_input_v3 IME state machine
    WlImeStateMachine ime;

    // Subsurface planes
    std::vector<DcompPlane*> underlay_planes;
    std::vector<DcompPlane*> overlay_planes;
    WlShmBuffer plane_container_buffer;
};

// Internal cross-file helpers
void wl_emit_event(DcompWindow* win, const DcompEvent& ev);
void wl_window_on_presented(DcompWindow* win);
DcompResult wl_egl_init(DcompWindow* win);
void wl_egl_destroy(DcompWindow* win);
void wl_egl_cancel_frame_callback(DcompWindow* win);
void wl_portal_init(DcompWindow* win);
void wl_portal_destroy(DcompWindow* win);
// The portal connection's fd (-1 for none) and the poll events it waits for.
int wl_portal_get_fd(DcompWindow* win, short& out_events);
// Milliseconds until the portal has something to do without input (a reply deadline, a retry), or -1 for never.
int wl_portal_timeout_ms(DcompWindow* win);
// Reads and writes what the connection can without blocking and runs what is due; emits THEME_CHANGED.
void wl_portal_dispatch(DcompWindow* win);

void wl_planes_reposition_all(DcompWindow* win);
void wl_planes_before_parent_commit(DcompWindow* win);
void wl_planes_after_parent_commit(DcompWindow* win);
void wl_planes_orphan_all(DcompWindow* win);
