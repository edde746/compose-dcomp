#include "win_ime_echo.h"

#include <cstdio>
#include <cstdlib>
#include <vector>

static void require_cond(bool cond, const char* msg) {
    if (!cond) {
        std::fprintf(stderr, "win_ime_test FAILED: %s\n", msg);
        std::exit(1);
    }
}

int main() {
    // 1. GCS_RESULTSTR("漢\U00020000") followed by matching WM_IME_CHAR echoes -> ALL suppressed,
    //    followed immediately by a genuine standalone WM_IME_CHAR('字') -> committed once.
    {
        WinImeCharEchoMatcher matcher;
        const std::vector<uint16_t> result = {0x6F22, 0xD840, 0xDC00};
        matcher.record_committed_result(result.data(), static_cast<uint32_t>(result.size()));

        uint16_t out[2]{};
        require_cond(matcher.consume_wm_ime_char(0x6F22, out) == 0, "echo unit 0 ('漢') must be suppressed");
        require_cond(matcher.consume_wm_ime_char(0xD840, out) == 0, "echo unit 1 (high surrogate) must be suppressed");
        require_cond(matcher.consume_wm_ime_char(0xDC00, out) == 0, "echo unit 2 (low surrogate) must be suppressed");

        require_cond(matcher.consume_wm_ime_char(0x5B57, out) == 1 && out[0] == 0x5B57,
                     "standalone WM_IME_CHAR after matched echoes must commit");
    }

    // 2. GCS_RESULTSTR("漢") followed immediately by a NON-matching standalone WM_IME_CHAR('A')
    //    (no echo from IME) -> must NOT drop 'A'!
    {
        WinImeCharEchoMatcher matcher;
        const uint16_t res = 0x6F22;
        matcher.record_committed_result(&res, 1);

        uint16_t out[2]{};
        require_cond(matcher.consume_wm_ime_char(static_cast<uint16_t>('A'), out) == 1 && out[0] == 'A',
                     "non-echo WM_IME_CHAR must not be swallowed");
        // Subsequent '漢' after mismatch cleared the echo buffer must also commit cleanly
        require_cond(matcher.consume_wm_ime_char(0x6F22, out) == 1 && out[0] == 0x6F22,
                     "WM_IME_CHAR after cleared echo buffer must commit");
    }

    // 3. Partial echo followed by non-echo surrogate pair -> partial echo suppressed, surrogate pair committed!
    {
        WinImeCharEchoMatcher matcher;
        const std::vector<uint16_t> result = {0x65E5, 0x672C};
        matcher.record_committed_result(result.data(), static_cast<uint32_t>(result.size()));

        uint16_t out[2]{};
        require_cond(matcher.consume_wm_ime_char(0x65E5, out) == 0, "first echo unit must be suppressed");
        require_cond(matcher.consume_wm_ime_char(0xD840, out) == 0, "standalone high surrogate buffered");
        require_cond(matcher.consume_wm_ime_char(0xDC00, out) == 2 && out[0] == 0xD840 && out[1] == 0xDC00,
                     "standalone surrogate pair must commit cleanly");
    }

    // 4. U+1F600 (0xD83D 0xDE00) committed -> standalone U+1F601 (0xD83D 0xDE01) sharing the
    //    same high surrogate must NOT lose its high surrogate or be dropped!
    {
        WinImeCharEchoMatcher matcher;
        const std::vector<uint16_t> grinning = {0xD83D, 0xDE00}; // U+1F600
        matcher.record_committed_result(grinning.data(), static_cast<uint32_t>(grinning.size()));

        uint16_t out[2]{};
        require_cond(matcher.consume_wm_ime_char(0xD83D, out) == 0, "high surrogate of U+1F601 must buffer");
        require_cond(matcher.consume_wm_ime_char(0xDE01, out) == 2 && out[0] == 0xD83D && out[1] == 0xDE01,
                     "standalone U+1F601 after committed U+1F600 must commit intact");

        // Also test matching U+1F600 echo followed immediately by standalone U+1F601
        matcher.record_committed_result(grinning.data(), static_cast<uint32_t>(grinning.size()));
        require_cond(matcher.consume_wm_ime_char(0xD83D, out) == 0, "echo high surrogate buffered");
        require_cond(matcher.consume_wm_ime_char(0xDE00, out) == 0, "echo U+1F600 suppressed");
        require_cond(matcher.consume_wm_ime_char(0xD83D, out) == 0, "standalone U+1F601 high surrogate buffered");
        require_cond(matcher.consume_wm_ime_char(0xDE01, out) == 2 && out[0] == 0xD83D && out[1] == 0xDE01,
                     "standalone U+1F601 after matched U+1F600 echo must commit intact");

        // Multi-scalar result ("漢" + U+1F600) -> partial echo "漢" -> standalone U+1F601
        const std::vector<uint16_t> mixed = {0x6F22, 0xD83D, 0xDE00};
        matcher.record_committed_result(mixed.data(), static_cast<uint32_t>(mixed.size()));
        require_cond(matcher.consume_wm_ime_char(0x6F22, out) == 0, "first scalar echo '漢' suppressed");
        require_cond(matcher.consume_wm_ime_char(0xD83D, out) == 0, "standalone U+1F601 high surrogate buffered");
        require_cond(matcher.consume_wm_ime_char(0xDE01, out) == 2 && out[0] == 0xD83D && out[1] == 0xDE01,
                     "standalone U+1F601 after partial multi-scalar echo must commit intact");
    }

    // 5. Reset (e.g. WM_IME_ENDCOMPOSITION / WM_KEYDOWN) clears unconsumed echo buffer
    {
        WinImeCharEchoMatcher matcher;
        const uint16_t res = 0x6F22;
        matcher.record_committed_result(&res, 1);
        matcher.reset();

        uint16_t out[2]{};
        require_cond(matcher.consume_wm_ime_char(0x6F22, out) == 1 && out[0] == 0x6F22,
                     "WM_IME_CHAR after reset must commit");
        require_cond(matcher.consume_wm_ime_char(0xDC00, out) == 0, "lone low surrogate must be ignored");
        require_cond(matcher.consume_wm_ime_char(0x0000, out) == 0, "NUL unit must be ignored");
    }

    std::printf("win_ime_test: PASS (whole-scalar GCS_RESULTSTR -> WM_IME_CHAR echo matching & U+1F600/U+1F601)\n");
    return 0;
}
