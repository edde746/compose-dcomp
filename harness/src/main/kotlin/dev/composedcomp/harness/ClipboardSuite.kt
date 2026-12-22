package dev.composedcomp.harness

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val SAMPLE_TEXT = "compose-dcomp \uD83D\uDE80 café 日本語 λ\nsecond line"

internal val clipboardSuite = listOf(
    HarnessTest("text round trip", body = ::windowsRoundTrip),
    HarnessTest("text is exchanged with other Wayland clients", body = ::waylandExchange),
)

private fun windowsRoundTrip() {
    windowsOnly()
    harnessWindow {
        awaitShown()
        for (text in listOf(SAMPLE_TEXT, "short")) {
            check(setClipboardText(text)) { "The clipboard write was rejected" }
            check(getClipboardText() == text) { "Expected '$text', got '${getClipboardText()}'" }
        }
    }
}

private fun waylandExchange() {
    if (isWindows) skip("Wayland only")
    if (!Compositor.hasTool("wl-copy") || !Compositor.hasTool("wl-paste")) skip("wl-clipboard is not installed")
    harnessWindow {
        awaitShown()
        // Wayland only lets a client that received input set the selection.
        wtype("-k", "Shift_L")
        for (text in listOf("from another client λ", SAMPLE_TEXT)) {
            check(onIo { Compositor.runs(listOf("wl-copy", "--", text)) }) { "wl-copy failed" }
            eventually("the other client's text") { getClipboardText() == text }
        }
        // The input is older than the other client's copy, so the compositor may silently ignore this write. Either
        // way it must not hide what is copied next.
        setClipboardText("superseded")
        check(onIo { Compositor.runs(listOf("wl-copy", "--", "copied later")) }) { "wl-copy failed" }
        eventually("the text copied after our own write") { getClipboardText() == "copied later" }

        wtype("-k", "Shift_L")
        for (text in listOf("updated", SAMPLE_TEXT)) {
            check(setClipboardText(text)) { "The clipboard write was rejected" }
            // The host serves the paste from the UI thread, so the reader must not block it.
            val pasted = onIo { Compositor.output("wl-paste", "--no-newline") }
            check(pasted == text) { "Another client pasted '$pasted' instead of '$text'" }
        }
    }
}

private suspend fun <T> onIo(block: () -> T): T = withContext(Dispatchers.IO) { block() }
