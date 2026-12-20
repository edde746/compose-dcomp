#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <string>

// Exact UTF-8 <-> UTF-16 byte/code-unit conversion helpers for Wayland zwp_text_input_v3
// (which uses UTF-8 byte offsets and a 4000-byte surrounding-text limit) <-> Compose UTF-16.

inline int32_t wl_utf8_byte_offset_to_utf16(const std::string& utf8, int32_t byte_offset) {
    if (byte_offset < 0) return -1;
    const size_t target = std::min<size_t>(static_cast<size_t>(byte_offset), utf8.size());
    size_t i = 0;
    int32_t u16_pos = 0;
    while (i < target) {
        const uint8_t b = static_cast<uint8_t>(utf8[i]);
        size_t seq_len = 1;
        uint32_t cp = 0;
        if (b < 0x80u) {
            cp = b;
            seq_len = 1;
        } else if ((b & 0xE0u) == 0xC0u && i + 1 < utf8.size()) {
            cp = ((b & 0x1Fu) << 6) | (static_cast<uint8_t>(utf8[i + 1]) & 0x3Fu);
            seq_len = 2;
        } else if ((b & 0xF0u) == 0xE0u && i + 2 < utf8.size()) {
            cp = ((b & 0x0Fu) << 12) |
                 ((static_cast<uint8_t>(utf8[i + 1]) & 0x3Fu) << 6) |
                 (static_cast<uint8_t>(utf8[i + 2]) & 0x3Fu);
            seq_len = 3;
        } else if ((b & 0xF8u) == 0xF0u && i + 3 < utf8.size()) {
            cp = ((b & 0x07u) << 18) |
                 ((static_cast<uint8_t>(utf8[i + 1]) & 0x3Fu) << 12) |
                 ((static_cast<uint8_t>(utf8[i + 2]) & 0x3Fu) << 6) |
                 (static_cast<uint8_t>(utf8[i + 3]) & 0x3Fu);
            seq_len = 4;
        } else {
            cp = 0xFFFDu;
            seq_len = 1;
        }
        // Stop before counting a multi-byte character if target fell mid-character
        if (i + seq_len > target) break;
        u16_pos += (cp > 0xFFFFu) ? 2 : 1;
        i += seq_len;
    }
    return u16_pos;
}

inline int32_t wl_utf8_slice_utf16_len(const std::string& utf8, size_t start_byte, size_t end_byte) {
    if (start_byte >= utf8.size() || end_byte <= start_byte) return 0;
    const size_t s = start_byte;
    const size_t e = std::min(end_byte, utf8.size());
    const int32_t u16_s = wl_utf8_byte_offset_to_utf16(utf8, static_cast<int32_t>(s));
    const int32_t u16_e = wl_utf8_byte_offset_to_utf16(utf8, static_cast<int32_t>(e));
    return std::max<int32_t>(0, u16_e - u16_s);
}

inline void wl_append_codepoint_utf8(std::string& out, uint32_t cp) {
    if (cp < 0x80u) {
        out.push_back(static_cast<char>(cp));
    } else if (cp < 0x800u) {
        out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp < 0x10000u) {
        out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else {
        out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    }
}

// Encodes UTF-16 text + cursor/anchor offsets into a valid UTF-8 string guaranteed <= max_bytes
// (centered around the selection when truncation is required, never splitting surrogate pairs or UTF-8 bytes).
inline void wl_encode_surrounding_utf8(
    const uint16_t* u16,
    uint32_t len,
    int32_t cursor_u16,
    int32_t anchor_u16,
    size_t max_bytes,
    std::string& out_utf8,
    int32_t& out_cursor_byte,
    int32_t& out_anchor_byte
) {
    out_utf8.clear();
    out_cursor_byte = 0;
    out_anchor_byte = 0;
    if (!u16 || len == 0 || max_bytes == 0) return;

    const uint32_t cur = static_cast<uint32_t>(std::clamp<int32_t>(cursor_u16, 0, static_cast<int32_t>(len)));
    const uint32_t anc = static_cast<uint32_t>(std::clamp<int32_t>(anchor_u16, 0, static_cast<int32_t>(len)));

    // Step 1: encode full UTF-16 snippet tracking exact byte offsets of cursor and anchor
    std::string full;
    full.reserve(static_cast<size_t>(len) * 3u);
    size_t cur_byte = 0;
    size_t anc_byte = 0;
    uint32_t i = 0;
    while (i < len) {
        if (i == cur) cur_byte = full.size();
        if (i == anc) anc_byte = full.size();
        uint32_t cp = u16[i];
        uint32_t step = 1;
        if (cp >= 0xD800u && cp <= 0xDBFFu && i + 1 < len &&
            u16[i + 1] >= 0xDC00u && u16[i + 1] <= 0xDFFFu) {
            cp = 0x10000u + (((cp - 0xD800u) << 10) | (u16[i + 1] - 0xDC00u));
            step = 2;
        }
        wl_append_codepoint_utf8(full, cp);
        if (step == 2) {
            if (i + 1 == cur) cur_byte = full.size();
            if (i + 1 == anc) anc_byte = full.size();
        }
        i += step;
    }
    if (cur == len) cur_byte = full.size();
    if (anc == len) anc_byte = full.size();

    if (full.size() <= max_bytes) {
        out_utf8 = std::move(full);
        out_cursor_byte = static_cast<int32_t>(cur_byte);
        out_anchor_byte = static_cast<int32_t>(anc_byte);
        return;
    }

    // Step 2: window to <= max_bytes centered on cursor on valid UTF-8 boundaries
    const size_t half = max_bytes / 2u;
    size_t win_start = (cur_byte > half) ? (cur_byte - half) : 0u;
    size_t win_end = std::min(full.size(), win_start + max_bytes);
    if (win_end - win_start < max_bytes && win_end == full.size() && full.size() > max_bytes) {
        win_start = full.size() - max_bytes;
    }
    // Advance win_start forward to a UTF-8 lead byte
    while (win_start < win_end && (static_cast<uint8_t>(full[win_start]) & 0xC0u) == 0x80u) {
        ++win_start;
    }
    // Retreat win_end backward to a valid UTF-8 character boundary
    while (win_end > win_start && win_end < full.size() &&
           (static_cast<uint8_t>(full[win_end]) & 0xC0u) == 0x80u) {
        --win_end;
    }

    out_utf8.assign(full.data() + win_start, win_end - win_start);
    const size_t clamped_cur = std::clamp(cur_byte, win_start, win_end) - win_start;
    const size_t clamped_anc = std::clamp(anc_byte, win_start, win_end) - win_start;
    out_cursor_byte = static_cast<int32_t>(clamped_cur);
    out_anchor_byte = static_cast<int32_t>(clamped_anc);
}
