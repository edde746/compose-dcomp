package dev.composedcomp.internal

import dev.composedcomp.DirectCompositionCloseReason
import java.util.concurrent.atomic.AtomicReference

/**
 * How a running window ends without the user asking: a host failure ([fail]) or a lost window, delivered once as a
 * close request ([end]) before the window is torn down.
 */
internal class HostTermination(
    private val gate: WindowNativeGate,
    private val onException: (Throwable) -> Unit,
    /** Wakes the UI thread's loop out of its native wait. */
    private val wake: () -> Unit,
) {
    private val failure = AtomicReference<Throwable?>(null)

    val hasFailed: Boolean get() = failure.get() != null

    /**
     * A host failure while the window runs (graphics, a window request, presenting). The first one is latched before
     * anything else runs, native work for the window stops at once, and then it's reported to [onException], which
     * may close the window: the Failure is still delivered by [end].
     */
    fun fail(t: Throwable) {
        val first = failure.compareAndSet(null, t)
        wake() // before the gate trips, which would turn the wake into a no-op
        gate.trip()
        if (first || failure.get() !== t) onException(t)
    }

    /**
     * Ends the window once its loop has stopped: a latched failure, else [lost]. Native work for the window ends (waiting
     * for what's running), input is cancelled, the reason is delivered (even when the app already closed the window,
     * say from its exception handler), then [pump] runs the UI thread until the app closes. Errors from [cancelInput]
     * and [deliver] are reported, never skip a step. Null (nothing done) when the window neither failed nor was lost.
     */
    fun end(
        lost: Boolean,
        cancelInput: () -> Unit,
        deliver: (DirectCompositionCloseReason) -> Unit,
        isClosed: () -> Boolean,
        pump: () -> Unit,
    ): DirectCompositionCloseReason? {
        val reason = failure.get()?.let { DirectCompositionCloseReason.Failure(it) }
            ?: if (lost) DirectCompositionCloseReason.WindowLost else return null
        gate.close()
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
