#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

// Single unified UTF-16 <-> UTF-8 codec and Wayland zwp_text_input_v3 offset/surrounding helpers.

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

// Decodes one UTF-16 codepoint at str[i], advancing `step` by 1 or 2.
// Invalid lone surrogates (and embedded NUL when replace_nul is true) are replaced with U+FFFD
// so Wayland UTF-8 wire strings never contain invalid surrogates or premature C-string NULs.
inline uint32_t wl_decode_utf16_unit(
    const uint16_t* str,
    size_t i,
    bool has_limit,
    size_t limit,
    bool replace_nul,
    size_t& out_step
) {
    const uint16_t ch = str[i];
    out_step = 1;
    if (ch == 0 && replace_nul) {
        return 0xFFFDu;
    }
    if (ch >= 0xD800u && ch <= 0xDBFFu) {
        const bool next_avail = !has_limit || (i + 1 < limit);
        if (next_avail && str[i + 1] >= 0xDC00u && str[i + 1] <= 0xDFFFu) {
            out_step = 2;
            return 0x10000u + (((static_cast<uint32_t>(ch) - 0xD800u) << 10) |
                               (static_cast<uint32_t>(str[i + 1]) - 0xDC00u));
        }
        return 0xFFFDu; // Lone high surrogate
    }
    if (ch >= 0xDC00u && ch <= 0xDFFFu) {
        return 0xFFFDu; // Lone low surrogate
    }
    return ch;
}

// General UTF-16 -> UTF-8 encoder (NUL-terminated when max_chars < 0; length-bounded when max_chars >= 0).
inline std::string wl_utf16_to_utf8(const uint16_t* str, int32_t max_chars = -1) {
    std::string out;
    if (!str) return out;
    const bool has_limit = (max_chars >= 0);
    const size_t limit = has_limit ? static_cast<size_t>(max_chars) : 0u;
    size_t i = 0;
    while (!has_limit || i < limit) {
        if (!has_limit && str[i] == 0) break;
        size_t step = 1;
        const uint32_t cp = wl_decode_utf16_unit(str, i, has_limit, limit, /*replace_nul=*/false, step);
        wl_append_codepoint_utf8(out, cp);
        i += step;
    }
    return out;
}

// Strict UTF-8 -> UTF-16 decoder (replaces malformed/overlong/surrogate UTF-8 sequences with U+FFFD).
inline std::vector<uint16_t> wl_utf8_to_utf16(const std::string& s) {
    std::vector<uint16_t> out;
    out.reserve(s.size());
    size_t i = 0;
    const size_t n = s.size();
    auto is_cont = [](uint8_t b) { return (b & 0xC0u) == 0x80u; };
    while (i < n) {
        uint32_t cp = 0xFFFDu;
        const uint8_t b0 = static_cast<uint8_t>(s[i]);
        if ((b0 & 0x80u) == 0) {
            cp = b0;
            i += 1;
        } else if ((b0 & 0xE0u) == 0xC0u && i + 1 < n && is_cont(static_cast<uint8_t>(s[i + 1]))) {
            const uint32_t v = ((b0 & 0x1Fu) << 6) | (static_cast<uint8_t>(s[i + 1]) & 0x3Fu);
            if (v >= 0x80u) { cp = v; i += 2; } else { i += 1; }
        } else if ((b0 & 0xF0u) == 0xE0u && i + 2 < n &&
                   is_cont(static_cast<uint8_t>(s[i + 1])) && is_cont(static_cast<uint8_t>(s[i + 2]))) {
            const uint32_t v = ((b0 & 0x0Fu) << 12) |
                               ((static_cast<uint8_t>(s[i + 1]) & 0x3Fu) << 6) |
                               (static_cast<uint8_t>(s[i + 2]) & 0x3Fu);
            if (v >= 0x800u && !(v >= 0xD800u && v <= 0xDFFFu)) { cp = v; i += 3; } else { i += 1; }
        } else if ((b0 & 0xF8u) == 0xF0u && i + 3 < n &&
                   is_cont(static_cast<uint8_t>(s[i + 1])) &&
                   is_cont(static_cast<uint8_t>(s[i + 2])) &&
                   is_cont(static_cast<uint8_t>(s[i + 3]))) {
            const uint32_t v = ((b0 & 0x07u) << 18) |
                               ((static_cast<uint8_t>(s[i + 1]) & 0x3Fu) << 12) |
                               ((static_cast<uint8_t>(s[i + 2]) & 0x3Fu) << 6) |
                               (static_cast<uint8_t>(s[i + 3]) & 0x3Fu);
            if (v >= 0x10000u && v <= 0x10FFFFu) { cp = v; i += 4; } else { i += 1; }
        } else {
            i += 1;
        }
        if (cp <= 0xFFFFu) {
            out.push_back(static_cast<uint16_t>(cp));
        } else {
            cp -= 0x10000u;
            out.push_back(static_cast<uint16_t>(0xD800u | (cp >> 10)));
            out.push_back(static_cast<uint16_t>(0xDC00u | (cp & 0x3FFu)));
        }
    }
    return out;
}

// Converts a UTF-8 byte offset into a UTF-16 code-unit offset using identical validation rules.
inline int32_t wl_utf8_byte_offset_to_utf16(const std::string& utf8, int32_t byte_offset) {
    if (byte_offset < 0) return -1;
    const size_t target = std::min<size_t>(static_cast<size_t>(byte_offset), utf8.size());
    const size_t n = utf8.size();
    auto is_cont = [](uint8_t b) { return (b & 0xC0u) == 0x80u; };
    size_t i = 0;
    int32_t u16_pos = 0;
    while (i < target) {
        size_t seq_len = 1;
        uint32_t cp = 0xFFFDu;
        const uint8_t b0 = static_cast<uint8_t>(utf8[i]);
        if ((b0 & 0x80u) == 0) {
            cp = b0;
            seq_len = 1;
        } else if ((b0 & 0xE0u) == 0xC0u && i + 1 < n && is_cont(static_cast<uint8_t>(utf8[i + 1]))) {
            const uint32_t v = ((b0 & 0x1Fu) << 6) | (static_cast<uint8_t>(utf8[i + 1]) & 0x3Fu);
            if (v >= 0x80u) { cp = v; seq_len = 2; }
        } else if ((b0 & 0xF0u) == 0xE0u && i + 2 < n &&
                   is_cont(static_cast<uint8_t>(utf8[i + 1])) && is_cont(static_cast<uint8_t>(utf8[i + 2]))) {
            const uint32_t v = ((b0 & 0x0Fu) << 12) |
                               ((static_cast<uint8_t>(utf8[i + 1]) & 0x3Fu) << 6) |
                               (static_cast<uint8_t>(utf8[i + 2]) & 0x3Fu);
            if (v >= 0x800u && !(v >= 0xD800u && v <= 0xDFFFu)) { cp = v; seq_len = 3; }
        } else if ((b0 & 0xF8u) == 0xF0u && i + 3 < n &&
                   is_cont(static_cast<uint8_t>(utf8[i + 1])) &&
                   is_cont(static_cast<uint8_t>(utf8[i + 2])) &&
                   is_cont(static_cast<uint8_t>(utf8[i + 3]))) {
            const uint32_t v = ((b0 & 0x07u) << 18) |
                               ((static_cast<uint8_t>(utf8[i + 1]) & 0x3Fu) << 12) |
                               ((static_cast<uint8_t>(utf8[i + 2]) & 0x3Fu) << 6) |
                               (static_cast<uint8_t>(utf8[i + 3]) & 0x3Fu);
            if (v >= 0x10000u && v <= 0x10FFFFu) { cp = v; seq_len = 4; }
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
    const size_t e = std::min(end_byte, utf8.size());
    const int32_t u16_s = wl_utf8_byte_offset_to_utf16(utf8, static_cast<int32_t>(start_byte));
    const int32_t u16_e = wl_utf8_byte_offset_to_utf16(utf8, static_cast<int32_t>(e));
    return std::max<int32_t>(0, u16_e - u16_s);
}

// Encodes UTF-16 text + cursor/anchor offsets into a sanitized, NUL-free, valid UTF-8 wire string
// guaranteed <= max_bytes (lone surrogates and embedded NUL are replaced with U+FFFD BEFORE computing
// wire byte offsets; truncation centers on selection on valid UTF-8 character boundaries).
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

    const size_t n = static_cast<size_t>(len);
    const size_t cur = static_cast<size_t>(std::clamp<int32_t>(cursor_u16, 0, static_cast<int32_t>(len)));
    const size_t anc = static_cast<size_t>(std::clamp<int32_t>(anchor_u16, 0, static_cast<int32_t>(len)));

    std::string full;
    full.reserve(n * 3u);
    size_t cur_byte = 0;
    size_t anc_byte = 0;
    size_t i = 0;
    while (i < n) {
        if (i == cur) cur_byte = full.size();
        if (i == anc) anc_byte = full.size();
        size_t step = 1;
        const uint32_t cp = wl_decode_utf16_unit(u16, i, /*has_limit=*/true, n, /*replace_nul=*/true, step);
        wl_append_codepoint_utf8(full, cp);
        if (step == 2) {
            if (i + 1 == cur) cur_byte = full.size();
            if (i + 1 == anc) anc_byte = full.size();
        }
        i += step;
    }
    if (cur == n) cur_byte = full.size();
    if (anc == n) anc_byte = full.size();

    if (full.size() <= max_bytes) {
        out_utf8 = std::move(full);
        out_cursor_byte = static_cast<int32_t>(cur_byte);
        out_anchor_byte = static_cast<int32_t>(anc_byte);
        return;
    }

    const size_t sel_mid = (cur_byte + anc_byte) / 2u;
    const size_t half = max_bytes / 2u;
    size_t win_start = (sel_mid > half) ? (sel_mid - half) : 0u;
    size_t win_end = std::min(full.size(), win_start + max_bytes);
    if (win_end - win_start < max_bytes && win_end == full.size() && full.size() > max_bytes) {
        win_start = full.size() - max_bytes;
    }
    while (win_start < win_end && (static_cast<uint8_t>(full[win_start]) & 0xC0u) == 0x80u) {
        ++win_start;
    }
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
