#pragma once

#include "dcomp_host.h"
#include "wl_ime_utf.h"
#include "text-input-unstable-v3-client-protocol.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <string>
#include <vector>

static_assert(sizeof(DcompImeUpdate) == 64, "DcompImeUpdate ABI size mismatch");
static_assert(sizeof(DcompImeState) == 56, "DcompImeState ABI size mismatch");

// Compile-time verification against wayland-scanner-generated text-input-unstable-v3 enums.
static_assert(ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE == 0x0u, "zwp_text_input_v3 hint NONE mismatch");
static_assert(ZWP_TEXT_INPUT_V3_CONTENT_HINT_SENSITIVE_DATA == 0x80u, "zwp_text_input_v3 hint SENSITIVE_DATA mismatch");
static_assert(ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NORMAL == 0u, "zwp_text_input_v3 purpose NORMAL mismatch");
static_assert(ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NUMBER == 3u, "zwp_text_input_v3 purpose NUMBER mismatch");
static_assert(ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PHONE == 4u, "zwp_text_input_v3 purpose PHONE mismatch");
static_assert(ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_URL == 5u, "zwp_text_input_v3 purpose URL mismatch");
static_assert(ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_EMAIL == 6u, "zwp_text_input_v3 purpose EMAIL mismatch");
static_assert(ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PASSWORD == 8u, "zwp_text_input_v3 purpose PASSWORD mismatch");
static_assert(ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD == 0u, "zwp_text_input_v3 cause INPUT_METHOD mismatch");
static_assert(ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER == 1u, "zwp_text_input_v3 cause OTHER mismatch");

struct WlImeProtocolOps {
    void* ctx{nullptr};
    void (*enable)(void* ctx){nullptr};
    void (*disable)(void* ctx){nullptr};
    void (*set_content_type)(void* ctx, uint32_t hint, uint32_t purpose){nullptr};
    void (*set_cursor_rectangle)(void* ctx, int32_t x, int32_t y, int32_t w, int32_t h){nullptr};
    void (*set_surrounding_text)(void* ctx, const char* utf8, int32_t cursor_byte, int32_t anchor_byte){nullptr};
    void (*set_text_change_cause)(void* ctx, uint32_t cause){nullptr};
    void (*commit)(void* ctx){nullptr};
    void (*flush)(void* ctx){nullptr};
    void (*emit_update)(void* ctx, const DcompImeUpdate& update){nullptr};
};

// Pure, protocol-compliant zwp_text_input_v3 state machine (per-editor session IDs, commit-serial
// tracking, deferred outbound updates on same-session serial mismatch, password isolation, and
// atomic DcompImeUpdate delivery).
struct WlImeStateMachine {
    bool surface_entered{false};
    bool enabled{false};
    bool protocol_enabled{false};
    bool composing{false};
    uint64_t session_id{0};
    uint32_t commit_serial{0};
    uint32_t session_enable_serial{0};
    bool defer_outbound_until_matching_done{false};
    bool has_deferred_outbound{false};

    // Per-editor desired outbound state (wiped completely on every session change or disable)
    int32_t purpose{DCOMP_IME_PURPOSE_NORMAL};
    bool has_cursor_rect{false};
    int32_t cursor_x_px{0};
    int32_t cursor_y_px{0};
    int32_t cursor_w_px{1};
    int32_t cursor_h_px{20};
    bool has_surrounding{false};
    std::string surrounding_utf8;
    int32_t surrounding_cursor_byte{0};
    int32_t surrounding_anchor_byte{0};
    bool last_change_from_ime{false};

    // Granular outbound dirty flags for incremental same-session commits
    bool content_type_dirty{false};
    bool cursor_rect_dirty{false};
    bool surrounding_dirty{false};

    // Pending incoming double-buffered events (applied & cleared atomically on done)
    bool pending_preedit_set{false};
    std::string pending_preedit_utf8;
    int32_t pending_preedit_cbegin{-1};
    int32_t pending_preedit_cend{-1};
    bool pending_commit_set{false};
    std::string pending_commit_utf8;
    bool pending_delete_set{false};
    uint32_t pending_delete_before_bytes{0};
    uint32_t pending_delete_after_bytes{0};

    void clear_pending() {
        pending_preedit_set = false;
        pending_preedit_utf8.clear();
        pending_preedit_cbegin = -1;
        pending_preedit_cend = -1;
        pending_commit_set = false;
        pending_commit_utf8.clear();
        pending_delete_set = false;
        pending_delete_before_bytes = 0;
        pending_delete_after_bytes = 0;
    }

    void clear_editor_state() {
        purpose = DCOMP_IME_PURPOSE_NORMAL;
        has_cursor_rect = false;
        cursor_x_px = 0;
        cursor_y_px = 0;
        cursor_w_px = 1;
        cursor_h_px = 20;
        has_surrounding = false;
        surrounding_utf8.clear();
        surrounding_cursor_byte = 0;
        surrounding_anchor_byte = 0;
        last_change_from_ime = false;
        content_type_dirty = false;
        cursor_rect_dirty = false;
        surrounding_dirty = false;
        composing = false;
        defer_outbound_until_matching_done = false;
        has_deferred_outbound = false;
        clear_pending();
    }

    static void map_content_type(int32_t p, uint32_t& out_hint, uint32_t& out_purpose) {
        out_hint = ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE;
        switch (p) {
            case DCOMP_IME_PURPOSE_PASSWORD:
                out_hint = ZWP_TEXT_INPUT_V3_CONTENT_HINT_SENSITIVE_DATA;
                out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PASSWORD;
                break;
            case DCOMP_IME_PURPOSE_NUMBER:
                out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NUMBER;
                break;
            case DCOMP_IME_PURPOSE_EMAIL:
                out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_EMAIL;
                break;
            case DCOMP_IME_PURPOSE_URL:
                out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_URL;
                break;
            case DCOMP_IME_PURPOSE_PHONE:
                out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PHONE;
                break;
            case DCOMP_IME_PURPOSE_NORMAL:
            default:
                out_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NORMAL;
                break;
        }
    }

    void send_disable_commit(const WlImeProtocolOps& ops) {
        if (!protocol_enabled) return;
        if (ops.disable) ops.disable(ops.ctx);
        if (ops.commit) ops.commit(ops.ctx);
        commit_serial++;
        protocol_enabled = false;
    }

    void send_state_commit(const WlImeProtocolOps& ops, bool send_enable, float dpi_scale) {
        if (!surface_entered || !enabled || session_id == 0) return;
        const bool send_content = send_enable || content_type_dirty;
        const bool send_cursor = has_cursor_rect && (send_enable || cursor_rect_dirty);
        const bool send_surrounding =
            has_surrounding && purpose != DCOMP_IME_PURPOSE_PASSWORD && (send_enable || surrounding_dirty);

        if (!send_enable && !send_content && !send_cursor && !send_surrounding) {
            has_deferred_outbound = false;
            return;
        }

        if (send_enable && ops.enable) {
            ops.enable(ops.ctx);
        }
        if (send_content && ops.set_content_type) {
            uint32_t hint = ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE;
            uint32_t wl_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NORMAL;
            map_content_type(purpose, hint, wl_purpose);
            ops.set_content_type(ops.ctx, hint, wl_purpose);
        }
        if (send_cursor && ops.set_cursor_rectangle) {
            const float s = (dpi_scale > 0.0f) ? dpi_scale : 1.0f;
            const int32_t lx = static_cast<int32_t>(std::lround(cursor_x_px / s));
            const int32_t ly = static_cast<int32_t>(std::lround(cursor_y_px / s));
            const int32_t lw = std::max<int32_t>(1, static_cast<int32_t>(std::lround(cursor_w_px / s)));
            const int32_t lh = std::max<int32_t>(1, static_cast<int32_t>(std::lround(cursor_h_px / s)));
            ops.set_cursor_rectangle(ops.ctx, lx, ly, lw, lh);
        }
        // Defense-in-depth: never transmit surrounding text for password fields.
        if (send_surrounding && ops.set_surrounding_text) {
            ops.set_surrounding_text(ops.ctx, surrounding_utf8.c_str(), surrounding_cursor_byte, surrounding_anchor_byte);
            if (ops.set_text_change_cause) {
                ops.set_text_change_cause(
                    ops.ctx,
                    last_change_from_ime
                        ? ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD
                        : ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER
                );
            }
        }
        if (ops.commit) ops.commit(ops.ctx);
        commit_serial++;
        content_type_dirty = false;
        cursor_rect_dirty = false;
        surrounding_dirty = false;
        has_deferred_outbound = false;
        if (send_enable) {
            session_enable_serial = commit_serial;
            protocol_enabled = true;
        }
        if (ops.flush) ops.flush(ops.ctx);
    }

    void on_enter(const WlImeProtocolOps& ops, float dpi_scale) {
        surface_entered = true;
        protocol_enabled = false;
        defer_outbound_until_matching_done = false;
        has_deferred_outbound = false;
        clear_pending();
        if (enabled && session_id != 0) {
            send_state_commit(ops, /*send_enable=*/true, dpi_scale);
        }
    }

    void on_leave(const WlImeProtocolOps& ops) {
        surface_entered = false;
        protocol_enabled = false;
        defer_outbound_until_matching_done = false;
        has_deferred_outbound = false;
        clear_pending();
        if (composing && enabled && session_id != 0) {
            const uint64_t sid = session_id;
            composing = false;
            DcompImeUpdate upd{};
            upd.struct_size = sizeof(upd);
            upd.flags = DCOMP_IME_FLAG_CLEAR_PREEDIT;
            upd.session_id = sid;
            upd.preedit_cursor_start = -1;
            upd.preedit_cursor_end = -1;
            if (ops.emit_update) ops.emit_update(ops.ctx, upd);
        } else {
            composing = false;
        }
    }

    void on_unmap(const WlImeProtocolOps& ops) {
        clear_pending();
        defer_outbound_until_matching_done = false;
        has_deferred_outbound = false;
        if (surface_entered && protocol_enabled) {
            send_disable_commit(ops);
            if (ops.flush) ops.flush(ops.ctx);
        }
        if (composing && enabled && session_id != 0) {
            const uint64_t sid = session_id;
            composing = false;
            DcompImeUpdate upd{};
            upd.struct_size = sizeof(upd);
            upd.flags = DCOMP_IME_FLAG_CLEAR_PREEDIT;
            upd.session_id = sid;
            upd.preedit_cursor_start = -1;
            upd.preedit_cursor_end = -1;
            if (ops.emit_update) ops.emit_update(ops.ctx, upd);
        } else {
            composing = false;
        }
    }

    void on_preedit(const char* text, int32_t cbegin, int32_t cend) {
        if (text && *text) {
            pending_preedit_set = true;
            pending_preedit_utf8 = text;
            pending_preedit_cbegin = cbegin;
            pending_preedit_cend = cend;
        } else {
            pending_preedit_set = false;
            pending_preedit_utf8.clear();
            pending_preedit_cbegin = -1;
            pending_preedit_cend = -1;
        }
    }

    void on_commit_string(const char* text) {
        if (text && *text) {
            pending_commit_set = true;
            pending_commit_utf8 = text;
        } else {
            pending_commit_set = false;
            pending_commit_utf8.clear();
        }
    }

    void on_delete_surrounding(uint32_t before_bytes, uint32_t after_bytes) {
        pending_delete_set = true;
        pending_delete_before_bytes = before_bytes;
        pending_delete_after_bytes = after_bytes;
    }

    void on_done(const WlImeProtocolOps& ops, uint32_t serial, float dpi_scale) {
        // Snapshot & clear pending double-buffered state BEFORE any callbacks (re-entrancy safe).
        const bool has_delete = pending_delete_set;
        const uint32_t del_before_bytes = pending_delete_before_bytes;
        const uint32_t del_after_bytes = pending_delete_after_bytes;
        const bool has_commit = pending_commit_set;
        std::string commit_utf8 = std::move(pending_commit_utf8);
        const bool has_preedit = pending_preedit_set;
        std::string preedit_utf8 = std::move(pending_preedit_utf8);
        const int32_t preedit_cbegin = pending_preedit_cbegin;
        const int32_t preedit_cend = pending_preedit_cend;
        clear_pending();

        if (!surface_entered || !enabled || !protocol_enabled || session_id == 0) {
            return;
        }

        // Drop stale batches committed before the current editor session was enabled.
        if (static_cast<int32_t>(serial - session_enable_serial) < 0) {
            return;
        }

        const bool serial_matches = (serial == commit_serial);
        if (!serial_matches) {
            // Same editor session, but compositor hasn't processed our latest commit yet:
            // apply edits as required by zwp_text_input_v3::done, and defer outbound state
            // requests until a done event with a matching serial arrives.
            defer_outbound_until_matching_done = true;
        } else {
            defer_outbound_until_matching_done = false;
        }

        const uint64_t active_sid = session_id;
        const bool was_composing = composing;

        // Compute deletion counts from an immutable snapshot of surrounding text using
        // min(cursor, anchor) for before_length and max(cursor, anchor) for after_length.
        uint32_t delete_before_u16 = 0;
        uint32_t delete_after_u16 = 0;
        if (has_delete && (del_before_bytes > 0 || del_after_bytes > 0) &&
            has_surrounding && purpose != DCOMP_IME_PURPOSE_PASSWORD) {
            const size_t n = surrounding_utf8.size();
            const size_t cur_b = std::min<size_t>(
                static_cast<size_t>(std::max<int32_t>(0, surrounding_cursor_byte)), n
            );
            const size_t anc_b = std::min<size_t>(
                static_cast<size_t>(std::max<int32_t>(0, surrounding_anchor_byte)), n
            );
            const size_t sel_min_b = std::min(cur_b, anc_b);
            const size_t sel_max_b = std::max(cur_b, anc_b);
            const size_t del_start_b = (del_before_bytes <= sel_min_b) ? (sel_min_b - del_before_bytes) : 0u;
            const size_t del_end_b = std::min(n, sel_max_b + del_after_bytes);
            delete_before_u16 = static_cast<uint32_t>(wl_utf8_slice_utf16_len(surrounding_utf8, del_start_b, sel_min_b));
            delete_after_u16 = static_cast<uint32_t>(wl_utf8_slice_utf16_len(surrounding_utf8, sel_max_b, del_end_b));
        }

        std::vector<uint16_t> commit_u16;
        std::vector<uint16_t> preedit_u16;
        DcompImeUpdate upd{};
        upd.struct_size = sizeof(upd);
        upd.session_id = active_sid;
        upd.preedit_cursor_start = -1;
        upd.preedit_cursor_end = -1;

        // Step 1: Clear any existing preedit before delete/commit/new preedit
        if (was_composing) {
            upd.flags |= DCOMP_IME_FLAG_CLEAR_PREEDIT;
        }
        // Step 2: Delete surrounding text
        if (delete_before_u16 > 0 || delete_after_u16 > 0) {
            upd.flags |= DCOMP_IME_FLAG_DELETE_SURROUND;
            upd.delete_before_u16 = delete_before_u16;
            upd.delete_after_u16 = delete_after_u16;
        }
        // Step 3: Commit string
        if (has_commit) {
            commit_u16 = wl_utf8_to_utf16(commit_utf8);
            upd.flags |= DCOMP_IME_FLAG_COMMIT;
            upd.commit_utf16 = commit_u16.empty() ? nullptr : commit_u16.data();
            upd.commit_len = static_cast<uint32_t>(commit_u16.size());
        }
        // Step 4: New preedit string
        const bool has_new_preedit = has_preedit && !preedit_utf8.empty();
        if (has_new_preedit) {
            preedit_u16 = wl_utf8_to_utf16(preedit_utf8);
            upd.flags |= DCOMP_IME_FLAG_PREEDIT | DCOMP_IME_FLAG_PREEDIT_CURSOR;
            upd.preedit_utf16 = preedit_u16.empty() ? nullptr : preedit_u16.data();
            upd.preedit_len = static_cast<uint32_t>(preedit_u16.size());
            upd.preedit_cursor_start = wl_utf8_byte_offset_to_utf16(preedit_utf8, preedit_cbegin);
            upd.preedit_cursor_end = wl_utf8_byte_offset_to_utf16(preedit_utf8, preedit_cend);
        }

        composing = has_new_preedit;

        if (upd.flags != 0 && ops.emit_update) {
            ops.emit_update(ops.ctx, upd);
        }

        // Flush any deferred outbound state once a matching done arrives for the active editor.
        if (serial_matches && has_deferred_outbound && surface_entered && enabled && protocol_enabled &&
            session_id == active_sid) {
            has_deferred_outbound = false;
            send_state_commit(ops, /*send_enable=*/false, dpi_scale);
        }
    }

    void on_set_state(const WlImeProtocolOps& ops, const DcompImeState& st, float dpi_scale) {
        const bool want_enabled = ((st.flags & DCOMP_IME_STATE_ENABLED) != 0) && (st.session_id != 0);
        const bool is_new_or_toggled = (want_enabled != enabled) || (want_enabled && st.session_id != session_id);

        if (!want_enabled) {
            const bool was_proto_enabled = protocol_enabled;
            enabled = false;
            session_id = 0;
            clear_editor_state();
            if (surface_entered && was_proto_enabled) {
                send_disable_commit(ops);
                if (ops.flush) ops.flush(ops.ctx);
            }
            return;
        }

        if (is_new_or_toggled) {
            // Editor boundary: disable previous editor session (if any) and wipe ALL prior state
            // before installing and enabling the new editor's own initial state.
            if (surface_entered && protocol_enabled) {
                send_disable_commit(ops);
            }
            clear_editor_state();
            enabled = true;
            session_id = st.session_id;
            purpose = st.purpose;
            if ((st.flags & DCOMP_IME_STATE_HAS_CURSOR_RECT) != 0) {
                cursor_x_px = st.cursor_x_px;
                cursor_y_px = st.cursor_y_px;
                cursor_w_px = std::max<int32_t>(1, st.cursor_w_px);
                cursor_h_px = std::max<int32_t>(1, st.cursor_h_px);
                has_cursor_rect = true;
            }
            if (purpose != DCOMP_IME_PURPOSE_PASSWORD && (st.flags & DCOMP_IME_STATE_HAS_SURROUNDING) != 0) {
                wl_encode_surrounding_utf8(
                    st.surrounding_utf16,
                    st.surrounding_len,
                    st.surrounding_cursor,
                    st.surrounding_anchor,
                    3800u,
                    surrounding_utf8,
                    surrounding_cursor_byte,
                    surrounding_anchor_byte
                );
                has_surrounding = true;
            }
            last_change_from_ime = (st.flags & DCOMP_IME_STATE_FROM_IME) != 0;
            if (surface_entered) {
                send_state_commit(ops, /*send_enable=*/true, dpi_scale);
            }
            return;
        }

        // Incremental update for the SAME active editor session.
        bool force_reenable = false;
        if (st.purpose != purpose) {
            const bool entering_password = (st.purpose == DCOMP_IME_PURPOSE_PASSWORD);
            purpose = st.purpose;
            content_type_dirty = true;
            if (entering_password) {
                has_surrounding = false;
                surrounding_utf8.clear();
                surrounding_cursor_byte = 0;
                surrounding_anchor_byte = 0;
                surrounding_dirty = false;
                force_reenable = true;
            }
        }
        if ((st.flags & DCOMP_IME_STATE_HAS_CURSOR_RECT) != 0) {
            const int32_t w = std::max<int32_t>(1, st.cursor_w_px);
            const int32_t h = std::max<int32_t>(1, st.cursor_h_px);
            if (!has_cursor_rect ||
                cursor_x_px != st.cursor_x_px || cursor_y_px != st.cursor_y_px ||
                cursor_w_px != w || cursor_h_px != h) {
                cursor_x_px = st.cursor_x_px;
                cursor_y_px = st.cursor_y_px;
                cursor_w_px = w;
                cursor_h_px = h;
                has_cursor_rect = true;
                cursor_rect_dirty = true;
            }
        }
        if (purpose != DCOMP_IME_PURPOSE_PASSWORD && (st.flags & DCOMP_IME_STATE_HAS_SURROUNDING) != 0) {
            std::string utf8;
            int32_t cur_b = 0;
            int32_t anc_b = 0;
            wl_encode_surrounding_utf8(
                st.surrounding_utf16,
                st.surrounding_len,
                st.surrounding_cursor,
                st.surrounding_anchor,
                3800u,
                utf8,
                cur_b,
                anc_b
            );
            const bool from_ime = (st.flags & DCOMP_IME_STATE_FROM_IME) != 0;
            last_change_from_ime = from_ime;
            if (!has_surrounding ||
                surrounding_utf8 != utf8 ||
                surrounding_cursor_byte != cur_b ||
                surrounding_anchor_byte != anc_b) {
                surrounding_utf8 = std::move(utf8);
                surrounding_cursor_byte = cur_b;
                surrounding_anchor_byte = anc_b;
                has_surrounding = true;
                surrounding_dirty = true;
            }
        }

        const bool any_dirty = content_type_dirty || cursor_rect_dirty || surrounding_dirty;
        if (!any_dirty || !surface_entered) return;
        if (force_reenable && protocol_enabled) {
            send_disable_commit(ops);
            send_state_commit(ops, /*send_enable=*/true, dpi_scale);
            return;
        }
        if (!protocol_enabled) {
            send_state_commit(ops, /*send_enable=*/true, dpi_scale);
            return;
        }
        if (defer_outbound_until_matching_done) {
            has_deferred_outbound = true;
            return;
        }
        send_state_commit(ops, /*send_enable=*/false, dpi_scale);
    }

    void on_reset(const WlImeProtocolOps& ops, uint64_t sid, float dpi_scale) {
        if (sid != 0 && sid != session_id) return;
        composing = false;
        clear_pending();
        defer_outbound_until_matching_done = false;
        has_deferred_outbound = false;
        if (!surface_entered || !enabled || !protocol_enabled) return;
        send_disable_commit(ops);
        send_state_commit(ops, /*send_enable=*/true, dpi_scale);
    }
};
