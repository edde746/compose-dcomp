#pragma once

#include "dcomp_host.h"
#include "wl_keymap.h"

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
#if DCOMP_HAS_XDG_TOPLEVEL_ICON
#include "xdg-toplevel-icon-v1-client-protocol.h"
#endif

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

constexpr uint32_t kWlMaxIconDimension = 4096;
constexpr uint64_t kWlSynthMagic = 0x574C53594E544831ull; // "WLSYNTH1"

struct WlShmBuffer {
    wl_buffer* buffer{nullptr};
    wl_shm_pool* pool{nullptr};
    void* data{nullptr};
    size_t size_bytes{0};
    int fd{-1};
    uint32_t width{0};
    uint32_t height{0};
    bool busy{false};
};

struct WlGlobalState {
    std::mutex mutex;
    uint32_t init_refcount{0};
    std::atomic<bool> initialized{false};
    std::atomic<bool> debug_layer_enabled{false};
    std::atomic<bool> prefer_software{false};
    std::atomic<uint32_t> debug_error_count{0};
    std::atomic<uint64_t> plane_seq_gen{0};

    // Strict live-object leak tracking (parallel to DXGI ReportLiveObjects on Windows)
    std::atomic<uint32_t> live_windows{0};
    std::atomic<uint32_t> live_planes{0};
    std::atomic<uint32_t> live_synths{0};
    std::atomic<uint32_t> live_egl_contexts{0};

    // Active window & synthetic-underlay registries for validated lookups
    std::vector<DcompWindow*> active_windows;
    std::unordered_set<DcompSyntheticUnderlay*> active_synths;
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
std::string utf16_to_utf8(const uint16_t* str, int32_t max_chars = -1);
std::vector<uint16_t> utf8_to_utf16(const std::string& s);

bool wl_shm_create_buffer(wl_shm* shm, uint32_t width, uint32_t height, WlShmBuffer& out);
void wl_shm_destroy_buffer(WlShmBuffer& buf);

struct DcompSyntheticUnderlay {
    uint64_t magic{kWlSynthMagic};
    std::mutex mutex;
    DcompWindow* owner_window{nullptr};
    wl_display* display{nullptr};
    wl_shm* shm{nullptr};

    // Protected by `mutex`: plane attachment snapshot so background render_frame never races plane teardown
    DcompPlane* attached_plane{nullptr};
    wl_surface* attached_surface{nullptr};
    bool attached_visible{false};

    WlShmBuffer buffers[2];
    int front_idx{0};
    uint32_t width{1};
    uint32_t height{1};
    float last_phase_seconds{0.0f};
    std::atomic<uint64_t> present_count{0};

    // CPU-side shadow BGRA copy of latest frame for verification capture compositing
    std::vector<uint8_t> last_bgra;
};

struct DcompPlane {
    DcompWindow* owner{nullptr};
    DcompPlaneLayer layer{DCOMP_PLANE_UNDERLAY};
    int32_t z_order{0};
    uint64_t seq{0};
    bool visible{true};
    bool has_bounds{false};
    bool is_synced{false};
    float bounds_x{0.0f};
    float bounds_y{0.0f};
    float bounds_w{0.0f};
    float bounds_h{0.0f};
    float clip_l{0.0f};
    float clip_t{0.0f};
    float clip_r{0.0f};
    float clip_b{0.0f};

    wl_surface* surface{nullptr};
    wl_subsurface* subsurface{nullptr};
    wp_viewport* viewport{nullptr};

    DcompSyntheticUnderlay* synth{nullptr};
    wl_surface* external_child_surface{nullptr};
    wl_subsurface* external_child_subsurface{nullptr};
};

struct WlOutputInfo {
    uint32_t name{0};
    wl_output* output{nullptr};
    int32_t scale{1};
};

struct WlOfferFormats {
    bool has_utf8{false};
    bool has_plain{false};
    std::string preferred_mime;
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

    // Outputs tracked for integer scale fallback when fractional-scale-v1 is absent
    std::vector<WlOutputInfo> outputs;
    std::vector<wl_output*> entered_outputs;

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
    std::unordered_map<uint32_t, uint32_t> active_pointer_button_serials;
    std::unordered_map<int32_t, uint32_t> active_touch_serials;
    uint32_t active_gesture_serial{0};
    bool active_gesture_is_touch{false};
    int32_t active_gesture_id{0};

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

    // Clipboard state (per-offer MIME tracking + single-transfer probe/fetch cache)
    std::unordered_map<wl_data_offer*, WlOfferFormats> pending_offers;
    wl_data_offer* current_selection_offer{nullptr};
    bool offer_has_utf8{false};
    bool offer_has_plain{false};
    std::string offer_preferred_mime;
    wl_data_source* owned_selection_source{nullptr};
    std::string owned_clipboard_utf8;
    wl_data_offer* cached_clip_offer{nullptr};
    std::vector<uint16_t> cached_clip_utf16;
    bool cached_clip_valid{false};

    // Wakeup pipe / eventfd for cross-thread dcomp_window_wake()
    int wake_fd{-1};
    std::atomic<bool> wake_pending{false};

    // Window geometry & state
    uint32_t logical_width{960};
    uint32_t logical_height{600};
    uint32_t saved_normal_logical_w{960};
    uint32_t saved_normal_logical_h{600};
    uint32_t width_px{960};
    uint32_t height_px{600};
    uint32_t last_notified_width_px{0};
    uint32_t last_notified_height_px{0};
    float dpi_scale{1.0f};
    float last_notified_dpi_scale{0.0f};
    bool has_fractional_scale{false};
    bool configured{false};
    bool awaiting_remap_configure{false};
    bool visible{false};
    bool mapped{false};
    bool was_ever_mapped{false};
    bool pending_minimize_after_map{false};
    bool resizable{true};
    bool decorated{true};
    int32_t decoration_mode{DCOMP_DECORATION_NONE};
    int32_t pending_decoration_mode{DCOMP_DECORATION_NONE};
    bool has_pending_decoration{false};
    bool requested_maximized{false};
    bool requested_fullscreen{false};
    std::string pending_activation_token;
    bool debug_layer{false};
    bool debug_layer_active{false};
    bool prefer_software{false};
    bool is_software{false};
    bool closing{false};
    bool focused{false};
    bool pointer_inside{false};
    bool maximized{false};
    bool fullscreen{false};
    bool minimized{false};
    bool in_resize{false};
    int32_t cursor_id{DCOMP_CURSOR_ARROW};
    uint32_t min_width_px{0};
    uint32_t min_height_px{0};
    uint32_t max_width_px{0};
    uint32_t max_height_px{0};
    std::string title_utf8;

    // Pending xdg_toplevel::configure state applied on xdg_surface::configure
    int32_t pending_w{0};
    int32_t pending_h{0};
    bool pending_maximized{false};
    bool pending_fullscreen{false};
    bool pending_resizing{false};
    bool pending_activated{false};

    // Pointer / modifier tracking
    uint32_t modifiers{0};
    uint32_t active_mouse_buttons{0};
    float pointer_x_px{0.0f};
    float pointer_y_px{0.0f};
    float wheel_accum_x{0.0f};
    float wheel_accum_y{0.0f};
    bool wheel_has_v120{false};
    bool wheel_pending{false};
    std::unordered_map<int32_t, std::pair<float, float>> active_touches;

    // Frame pacing
    std::atomic<bool> frame_ready{true};
    std::atomic<uint64_t> present_count{0};

    // EGL / GLES 3.0 graphics state
    wl_egl_window* egl_window{nullptr};
    EGLDisplay egl_display{EGL_NO_DISPLAY};
    EGLConfig egl_config{nullptr};
    EGLContext egl_context{EGL_NO_CONTEXT};
    EGLSurface egl_surface{EGL_NO_SURFACE};
    void* gles_dl{nullptr};
    std::string adapter_name;
    bool egl_valid{false};
    bool graphics_dirty{false};

    // Callbacks
    DcompEventCallback on_event{nullptr};
    DcompSyncResizeCallback on_sync_resize{nullptr};
    void* user_data{nullptr};
    DcompImeCallback on_ime{nullptr};
    void* ime_user_data{nullptr};

    // Wayland zwp_text_input_v3 IME state
    bool ime_surface_entered{false};
    bool ime_enabled{false};
    bool ime_composing{false};
    int32_t ime_purpose{DCOMP_IME_PURPOSE_NORMAL};
    int32_t ime_cursor_x_px{0};
    int32_t ime_cursor_y_px{0};
    int32_t ime_cursor_w_px{1};
    int32_t ime_cursor_h_px{20};
    bool has_ime_cursor_rect{false};
    std::string ime_surrounding_utf8;
    int32_t ime_surrounding_cursor_byte{0};
    int32_t ime_surrounding_anchor_byte{0};
    bool has_ime_surrounding{false};
    bool pending_preedit_set{false};
    std::string pending_preedit_utf8;
    int32_t pending_preedit_cursor_begin{-1};
    int32_t pending_preedit_cursor_end{-1};
    bool pending_commit_set{false};
    std::string pending_commit_utf8;
    bool pending_delete_set{false};
    uint32_t pending_delete_before_bytes{0};
    uint32_t pending_delete_after_bytes{0};

    // Subsurface planes
    std::vector<DcompPlane*> underlay_planes;
    std::vector<DcompPlane*> overlay_planes;
    bool planes_need_commit{false};

    // Pre-swap framebuffer snapshot for thread-safe verification capture (active only in debug mode or one-shot)
    std::mutex capture_mutex;
    std::atomic<bool> capture_armed{false};
    std::vector<uint8_t> last_compose_rgba;
    uint32_t last_compose_w{0};
    uint32_t last_compose_h{0};
    std::string app_id_utf8{"dev.composedcomp"};
};

// Internal cross-file helpers
void wl_emit_event(DcompWindow* win, const DcompEvent& ev);
DcompResult wl_egl_init(DcompWindow* win);
void wl_egl_destroy(DcompWindow* win);
bool wl_egl_make_current(DcompWindow* win);
void wl_egl_arm_frame_callback(DcompWindow* win);
void wl_window_update_cursor(DcompWindow* win);
void wl_portal_init(DcompWindow* win);
void wl_portal_retire(DcompWindow* win);
void wl_portal_destroy(DcompWindow* win);
int wl_portal_get_fd(DcompWindow* win);
void wl_portal_dispatch(DcompWindow* win);

void wl_planes_rebuild_order(DcompWindow* win);
void wl_planes_reposition_all(DcompWindow* win);
void wl_planes_pre_commit(DcompWindow* win);
void wl_planes_detach_all(DcompWindow* win);
void wl_planes_orphan_all(DcompWindow* win);
void wl_planes_composite_for_capture(DcompWindow* win, uint8_t* dst_bgra, uint32_t w, uint32_t h, bool overlay_pass);
