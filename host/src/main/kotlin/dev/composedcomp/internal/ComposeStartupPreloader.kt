package dev.composedcomp.internal

import org.jetbrains.skia.FontMgr
import org.jetbrains.skiko.Library

/** Overlaps Skiko's cold-start cost with native device creation and Compose setup on the UI thread. */
internal object ComposeStartupPreloader {

    /**
     * Loads the Skiko native library and enumerates system fonts (otherwise paid by the first text layout)
     * on a daemon thread. Callers need no handshake: `Library.load()` blocks until an in-flight load
     * finishes and reports its own failure.
     */
    fun startAsync() {
        Thread({
            Library.load()
            FontMgr.default
        }, "compose-dcomp-skiko-prewarm").apply {
            isDaemon = true
            start()
        }
    }
}
