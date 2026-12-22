package dev.composedcomp.internal

import dev.composedcomp.DirectCompositionCloseReason

/**
 * How a running window ends without the user asking: a host failure ([fail]) or a lost window, delivered once as a
 * close request ([end]) before the window is torn down. UI thread only.
 */
internal class HostTermination(
    private val onException: (Throwable) -> Unit,
    /** Ends native work for the window: later draws, commits, requests and events are skipped. */
    private val stopNativeWork: () -> Unit,
    /** Wakes the UI thread's loop out of its native wait. */
    private val wake: () -> Unit,
) {
    private var failure: Throwable? = null

    val hasFailed: Boolean get() = failure != null

    /**
     * A host failure while the window runs (graphics, a window request, presenting). The first one is latched, native
     * work for the window stops at once, and then it's reported to [onException], which may close the window: the
     * Failure is still delivered by [end].
     */
    fun fail(t: Throwable) {
        val first = failure == null
        if (first) failure = t
        stopNativeWork()
        wake()
        if (first || failure !== t) onException(t)
    }

    /**
     * Ends the window once its loop has stopped: a latched failure, else [lost]. Native work for the window ends, input
     * is cancelled, the reason is delivered (even when the app already closed the window, say from its exception
     * handler), then [pump] runs the UI thread until the app closes. Errors from [cancelInput] and [deliver] are
     * reported, never skip a step. Null (nothing done) when the window neither failed nor was lost.
     */
    fun end(
        lost: Boolean,
        cancelInput: () -> Unit,
        deliver: (DirectCompositionCloseReason) -> Unit,
        isClosed: () -> Boolean,
        pump: () -> Unit,
    ): DirectCompositionCloseReason? {
        val reason = failure?.let { DirectCompositionCloseReason.Failure(it) }
            ?: if (lost) DirectCompositionCloseReason.WindowLost else return null
        stopNativeWork()
        try {
            cancelInput()
        } catch (t: Throwable) {
            onException(t)
        }
        try {
            deliver(reason)
        } catch (t: Throwable) {
            onException(t)
        }
        if (!isClosed()) pump()
        return reason
    }
}
