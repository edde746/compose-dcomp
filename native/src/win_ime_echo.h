#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

// Matches complete Unicode scalar values assembled from WM_IME_CHAR UTF-16 code units against a
// recently committed GCS_RESULTSTR. Matching whole characters (never half-surrogates) ensures
// genuine standalone supplementary characters sharing a high surrogate with the previous result
// (e.g. U+1F600 followed by standalone U+1F601) are never corrupted or dropped.
struct WinImeCharEchoMatcher {
    std::vector<uint32_t> pending_result_scalars;
    size_t pending_pos{0};
    uint16_t pending_high_surrogate{0};

    void record_committed_result(const uint16_t* utf16, uint32_t len) {
        pending_high_surrogate = 0;
        pending_pos = 0;
        pending_result_scalars.clear();
        if (!utf16 || len == 0) return;

        pending_result_scalars.reserve(len);
        for (uint32_t i = 0; i < len; ++i) {
            const uint16_t ch = utf16[i];
            if (ch >= 0xD800u && ch <= 0xDBFFu) {
                if (i + 1 < len && utf16[i + 1] >= 0xDC00u && utf16[i + 1] <= 0xDFFFu) {
                    const uint32_t scalar = 0x10000u +
                        (((static_cast<uint32_t>(ch) - 0xD800u) << 10) |
                         (static_cast<uint32_t>(utf16[i + 1]) - 0xDC00u));
                    pending_result_scalars.push_back(scalar);
                    ++i;
                }
                // Lone high surrogate in result cannot form a valid emitted scalar; skip it.
            } else if (ch >= 0xDC00u && ch <= 0xDFFFu) {
                // Lone low surrogate in result; skip it.
            } else if (ch != 0) {
                pending_result_scalars.push_back(static_cast<uint32_t>(ch));
            }
        }
    }

    void reset() {
        pending_result_scalars.clear();
        pending_pos = 0;
        pending_high_surrogate = 0;
    }

    // Processes one UTF-16 code unit from WM_IME_CHAR.
    // Returns 0 (suppressed whole-character echo, buffered high surrogate, or ignored unit),
    // 1 (BMP commit), or 2 (surrogate pair commit).
    uint32_t consume_wm_ime_char(uint16_t ch, uint16_t out_commit_units[2]) {
        // 1. Assemble the complete Unicode scalar before touching echo-matching state.
        uint32_t scalar = 0;
        uint16_t assembled[2]{};
        uint32_t assembled_len = 0;

        if (ch >= 0xD800u && ch <= 0xDBFFu) {
            pending_high_surrogate = ch;
            return 0;
        }
        if (ch >= 0xDC00u && ch <= 0xDFFFu) {
            if (pending_high_surrogate == 0) {
                return 0;
            }
            assembled[0] = pending_high_surrogate;
            assembled[1] = ch;
            assembled_len = 2;
            scalar = 0x10000u +
                (((static_cast<uint32_t>(pending_high_surrogate) - 0xD800u) << 10) |
                 (static_cast<uint32_t>(ch) - 0xDC00u));
            pending_high_surrogate = 0;
        } else {
            pending_high_surrogate = 0;
            if (ch == 0) return 0;
            assembled[0] = ch;
            assembled_len = 1;
            scalar = static_cast<uint32_t>(ch);
        }

        // 2. Compare the complete assembled scalar against the next expected GCS_RESULTSTR echo.
        if (pending_pos < pending_result_scalars.size()) {
            if (pending_result_scalars[pending_pos] == scalar) {
                ++pending_pos;
                if (pending_pos >= pending_result_scalars.size()) {
                    pending_result_scalars.clear();
                    pending_pos = 0;
                }
                return 0;
            }
            // Mismatch means this character is not an echo of GCS_RESULTSTR; clear remaining echo state
            // and emit the full assembled character (preserving surrogate pairs intact).
            pending_result_scalars.clear();
            pending_pos = 0;
        }

        out_commit_units[0] = assembled[0];
        if (assembled_len == 2) {
            out_commit_units[1] = assembled[1];
        }
        return assembled_len;
    }
};
