#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

// Matches WM_IME_CHAR UTF-16 code units against a recently committed GCS_RESULTSTR so only exact
// echoes of that result are suppressed, while genuine standalone WM_IME_CHAR characters (including
// UTF-16 surrogate pairs) are committed without loss or duplication.
struct WinImeCharEchoMatcher {
    std::vector<uint16_t> pending_result_units;
    size_t pending_pos{0};
    uint16_t pending_high_surrogate{0};

    void record_committed_result(const uint16_t* utf16, uint32_t len) {
        pending_high_surrogate = 0;
        pending_pos = 0;
        if (utf16 && len > 0) {
            pending_result_units.assign(utf16, utf16 + len);
        } else {
            pending_result_units.clear();
        }
    }

    void reset() {
        pending_result_units.clear();
        pending_pos = 0;
        pending_high_surrogate = 0;
    }

    // Processes one UTF-16 code unit from WM_IME_CHAR.
    // Returns 0 (suppressed echo, buffered high surrogate, or ignored unit), 1 (BMP commit), or 2 (surrogate pair commit).
    uint32_t consume_wm_ime_char(uint16_t ch, uint16_t out_commit_units[2]) {
        if (pending_pos < pending_result_units.size()) {
            if (pending_result_units[pending_pos] == ch) {
                ++pending_pos;
                if (pending_pos >= pending_result_units.size()) {
                    pending_result_units.clear();
                    pending_pos = 0;
                }
                return 0;
            }
            // Non-matching unit means this WM_IME_CHAR is not an echo of GCS_RESULTSTR.
            pending_result_units.clear();
            pending_pos = 0;
        }

        if (ch >= 0xD800u && ch <= 0xDBFFu) {
            pending_high_surrogate = ch;
            return 0;
        }
        if (ch >= 0xDC00u && ch <= 0xDFFFu) {
            if (pending_high_surrogate != 0) {
                out_commit_units[0] = pending_high_surrogate;
                out_commit_units[1] = ch;
                pending_high_surrogate = 0;
                return 2;
            }
            return 0;
        }
        pending_high_surrogate = 0;
        if (ch == 0) return 0;
        out_commit_units[0] = ch;
        return 1;
    }
};
