#pragma once

#include "dcomp_host.h"
#include "wl_ime_utf.h"
#include "text-input-unstable-v3-client-protocol.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <string>
#include <utility>
#include <vector>

static_assert(sizeof(DcompImeUpdate) == 64, "DcompImeUpdate ABI size mismatch");
static_assert(sizeof(DcompImeState) == 56, "DcompImeState ABI size mismatch");

// Outgoing side of the state machine: zwp_text_input_v3 requests plus the update callback to the host.
struct WlImeSink {
    virtual void enable() = 0;
    virtual void disable() = 0;
    virtual void set_content_type(uint32_t hint, uint32_t purpose) = 0;
    virtual void set_cursor_rectangle(int32_t x, int32_t y, int32_t w, int32_t h) = 0;
    virtual void set_surrounding_text(const char* utf8, int32_t cursor_byte, int32_t anchor_byte) = 0;
    virtual void set_text_change_cause(uint32_t cause) = 0;
    virtual void commit() = 0;
    virtual void emit_update(const DcompImeUpdate& update) = 0;

protected:
    ~WlImeSink() = default;
};

// zwp_text_input_v3 client state. An editor session (non-zero ID from the host) is enabled on the compositor
// exactly while the surface has text-input focus.
struct WlImeStateMachine {
    void on_enter(WlImeSink& sink, float dpi_scale) {
        entered = true;
        pending = {};
        if (session_id != 0) send_state(sink, /*enable=*/true, dpi_scale);
    }

    void on_leave(WlImeSink& sink) {
        entered = false;
        pending = {};
        awaiting_matching_done = false;
        if (preedit.text.empty()) return;
        preedit = {};
        DcompImeUpdate upd = make_update();
        upd.flags = DCOMP_IME_FLAG_CLEAR_PREEDIT;
        sink.emit_update(upd);
    }

    // The zwp_text_input_v3 object is going away; commit serials are counted per object.
    void on_text_input_destroyed(WlImeSink& sink) {
        on_leave(sink);
        commit_serial = 0;
    }

    void on_preedit(const char* text, int32_t cursor_begin, int32_t cursor_end) {
        pending.preedit = (text && *text) ? Preedit{text, cursor_begin, cursor_end} : Preedit{};
    }

    void on_commit_string(const char* text) {
        pending.commit = text ? text : "";
    }

    void on_delete_surrounding(uint32_t before_bytes, uint32_t after_bytes) {
        pending.delete_before = before_bytes;
        pending.delete_after = after_bytes;
    }

    void on_done(WlImeSink& sink, uint32_t serial, float dpi_scale) {
        const Pending batch = std::exchange(pending, {});
        // A batch sent before this editor was enabled belongs to the previous one.
        if (!active() || static_cast<int32_t>(serial - enable_serial) < 0) return;

        // On a stale serial the protocol still applies the edit but forbids state changes until a matching done.
        awaiting_matching_done = (serial != commit_serial);

        DcompImeUpdate upd = make_update();
        if (has_surrounding) {
            const size_t sel_min = static_cast<size_t>(std::min(surrounding_cursor, surrounding_anchor));
            const size_t sel_max = static_cast<size_t>(std::max(surrounding_cursor, surrounding_anchor));
            const size_t start = sel_min - std::min<size_t>(sel_min, batch.delete_before);
            upd.delete_before_u16 = wl_utf8_slice_utf16_len(surrounding, start, sel_min);
            upd.delete_after_u16 = wl_utf8_slice_utf16_len(surrounding, sel_max, sel_max + batch.delete_after);
        }
        const bool deletes = upd.delete_before_u16 > 0 || upd.delete_after_u16 > 0;

        // KWin repeats the current preedit after every commit; an unchanged one needs no edit.
        if (deletes || !batch.commit.empty() || batch.preedit != preedit) {
            if (!preedit.text.empty()) upd.flags |= DCOMP_IME_FLAG_CLEAR_PREEDIT;
            if (deletes) upd.flags |= DCOMP_IME_FLAG_DELETE_SURROUND;
            const std::vector<uint16_t> commit_u16 = wl_utf8_to_utf16(batch.commit);
            if (!commit_u16.empty()) {
                upd.flags |= DCOMP_IME_FLAG_COMMIT;
                upd.commit_utf16 = commit_u16.data();
                upd.commit_len = static_cast<uint32_t>(commit_u16.size());
            }
            const std::vector<uint16_t> preedit_u16 = wl_utf8_to_utf16(batch.preedit.text);
            if (!preedit_u16.empty()) {
                upd.flags |= DCOMP_IME_FLAG_PREEDIT | DCOMP_IME_FLAG_PREEDIT_CURSOR;
                upd.preedit_utf16 = preedit_u16.data();
                upd.preedit_len = static_cast<uint32_t>(preedit_u16.size());
                upd.preedit_cursor_start = wl_utf8_byte_offset_to_utf16(batch.preedit.text, batch.preedit.cursor_begin);
                upd.preedit_cursor_end = wl_utf8_byte_offset_to_utf16(batch.preedit.text, batch.preedit.cursor_end);
            }
            preedit = batch.preedit;
            // The host may call on_set_state or on_reset from inside this callback; only live state is read below.
            sink.emit_update(upd);
        }

        send_changes(sink, dpi_scale);
    }

    void on_set_state(WlImeSink& sink, const DcompImeState& st, float dpi_scale) {
        const uint64_t new_session = (st.flags & DCOMP_IME_STATE_ENABLED) ? st.session_id : 0;
        const bool session_changed = new_session != session_id;
        if (session_changed) {
            if (active()) send_disable(sink);
            const bool still_entered = entered;
            const uint32_t serial = commit_serial;
            *this = {};
            entered = still_entered;
            commit_serial = serial;
            session_id = new_session;
            purpose = st.purpose;
        }
        if (session_id == 0) return;

        if (st.flags & DCOMP_IME_STATE_HAS_CURSOR_RECT) {
            const CursorRect rect{st.cursor_x_px, st.cursor_y_px, std::max(1, st.cursor_w_px), std::max(1, st.cursor_h_px)};
            if (!has_cursor_rect || rect != cursor_rect) {
                cursor_rect = rect;
                has_cursor_rect = true;
                cursor_rect_dirty = true;
            }
        }
        // Password text must never reach the compositor, whatever the caller passes.
        if ((st.flags & DCOMP_IME_STATE_HAS_SURROUNDING) && purpose != DCOMP_IME_PURPOSE_PASSWORD) {
            std::string text;
            int32_t cursor = 0;
            int32_t anchor = 0;
            wl_encode_surrounding_utf8(
                st.surrounding_utf16, st.surrounding_len, st.surrounding_cursor, st.surrounding_anchor,
                kMaxSurroundingBytes, text, cursor, anchor
            );
            change_from_ime = (st.flags & DCOMP_IME_STATE_FROM_IME) != 0;
            if (!has_surrounding || text != surrounding || cursor != surrounding_cursor || anchor != surrounding_anchor) {
                surrounding = std::move(text);
                surrounding_cursor = cursor;
                surrounding_anchor = anchor;
                has_surrounding = true;
                surrounding_dirty = true;
            }
        }

        if (session_changed && entered) {
            send_state(sink, /*enable=*/true, dpi_scale);
        } else {
            send_changes(sink, dpi_scale);
        }
    }

    // Drops the compositor's composition by re-enabling the same editor.
    void on_reset(WlImeSink& sink, uint64_t session, float dpi_scale) {
        if (session != session_id) return;
        preedit = {};
        pending = {};
        if (!active()) return;
        send_disable(sink);
        send_state(sink, /*enable=*/true, dpi_scale);
    }

private:
    // wl_display messages are limited to 4096 bytes and the protocol caps the text at 4000.
    static constexpr size_t kMaxSurroundingBytes = 3800;

    struct Preedit {
        std::string text;
        int32_t cursor_begin{0};
        int32_t cursor_end{0};
        bool operator==(const Preedit&) const = default;
    };
    struct Pending {
        Preedit preedit;
        std::string commit;
        uint32_t delete_before{0};
        uint32_t delete_after{0};
    };
    struct CursorRect {
        int32_t x{0};
        int32_t y{0};
        int32_t w{1};
        int32_t h{1};
        bool operator==(const CursorRect&) const = default;
    };

    bool entered{false};
    uint32_t commit_serial{0};
    uint32_t enable_serial{0};
    bool awaiting_matching_done{false};

    uint64_t session_id{0}; // 0 = no focused editor
    int32_t purpose{DCOMP_IME_PURPOSE_NORMAL};
    bool has_cursor_rect{false};
    bool cursor_rect_dirty{false};
    CursorRect cursor_rect;
    bool has_surrounding{false};
    bool surrounding_dirty{false};
    bool change_from_ime{false};
    std::string surrounding;
    int32_t surrounding_cursor{0};
    int32_t surrounding_anchor{0};

    Preedit preedit;  // composition the host currently shows
    Pending pending;  // incoming events, applied together on done

    bool active() const { return entered && session_id != 0; }

    DcompImeUpdate make_update() const {
        DcompImeUpdate upd{};
        upd.struct_size = sizeof(upd);
        upd.session_id = session_id;
        upd.preedit_cursor_start = -1;
        upd.preedit_cursor_end = -1;
        return upd;
    }

    void commit(WlImeSink& sink) {
        sink.commit();
        ++commit_serial;
    }

    void send_disable(WlImeSink& sink) {
        sink.disable();
        commit(sink);
    }

    void send_changes(WlImeSink& sink, float dpi_scale) {
        if (active() && !awaiting_matching_done && (cursor_rect_dirty || surrounding_dirty)) {
            send_state(sink, /*enable=*/false, dpi_scale);
        }
    }

    void send_state(WlImeSink& sink, bool enable, float dpi_scale) {
        if (enable) {
            sink.enable();
            send_content_type(sink);
        }
        if (has_cursor_rect && (enable || cursor_rect_dirty)) {
            const auto to_logical = [dpi_scale](int32_t px) { return static_cast<int32_t>(std::lround(px / dpi_scale)); };
            sink.set_cursor_rectangle(
                to_logical(cursor_rect.x), to_logical(cursor_rect.y),
                std::max(1, to_logical(cursor_rect.w)), std::max(1, to_logical(cursor_rect.h))
            );
        }
        if (has_surrounding && (enable || surrounding_dirty)) {
            sink.set_surrounding_text(surrounding.c_str(), surrounding_cursor, surrounding_anchor);
            sink.set_text_change_cause(
                change_from_ime ? ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD : ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER
            );
        }
        commit(sink);
        cursor_rect_dirty = false;
        surrounding_dirty = false;
        if (enable) {
            enable_serial = commit_serial;
            awaiting_matching_done = false;
        }
    }

    void send_content_type(WlImeSink& sink) const {
        uint32_t hint = ZWP_TEXT_INPUT_V3_CONTENT_HINT_NONE;
        uint32_t wl_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NORMAL;
        switch (purpose) {
            case DCOMP_IME_PURPOSE_PASSWORD:
                hint = ZWP_TEXT_INPUT_V3_CONTENT_HINT_SENSITIVE_DATA;
                wl_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PASSWORD;
                break;
            case DCOMP_IME_PURPOSE_NUMBER: wl_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NUMBER; break;
            case DCOMP_IME_PURPOSE_EMAIL: wl_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_EMAIL; break;
            case DCOMP_IME_PURPOSE_URL: wl_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_URL; break;
            case DCOMP_IME_PURPOSE_PHONE: wl_purpose = ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PHONE; break;
            default: break;
        }
        sink.set_content_type(hint, wl_purpose);
    }
};
