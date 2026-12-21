package dev.composedcomp.internal

import dev.composedcomp.SyntheticUnderlaySurface
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Whether native work for the window may run, decided on the UI thread (other threads only read it), and stopping
 * that work the same way however the window ends: lost, failed, closed or quit.
 */
internal class WindowNativeWork {
    private val live = AtomicBoolean(false)

    val isLive: Boolean get() = live.get()

    /** Synthetic underlays whose producers run on their own threads. */
    val synths = CopyOnWriteArrayList<SyntheticUnderlaySurface>()

    /** Set once the UI dispatcher exists: its waiting synchronous callers are answered by [stop]. */
    @Volatile var dispatcher: Win32UiDispatcher? = null

    fun start() {
        live.set(true)
    }

    /**
     * Stops native work for the window (UI thread), before anything that may wait for another thread or delete a
     * plane: draws, commits, requests and events are skipped from here on, other threads' synchronous calls get
     * their fallback (now and later), and each producer's frame in flight finishes before its producer stops.
     */
    fun stop() {
        live.set(false)
        dispatcher?.stopCalls()
        for (s in synths) s.stopProducer()
    }
}
