package dev.composedcomp.internal

import java.util.concurrent.ConcurrentLinkedQueue

/**
 * FIFO queue of native window mutations, filled from any thread and run on the UI thread.
 *
 * Mutations run only while [canRun] holds, which keeps them out of scene dispatches and frames, and never inside
 * one another. The UI thread flushes at the end of every scene dispatch, so a move or resize requested by a pointer
 * press still runs before the next event of the same native batch replaces the press serial it needs.
 *
 * One flush runs only what was queued when it began. A mutation can draw a frame that requests the next mutation, as
 * an animated window size does, and an unbounded flush would then never return to the event loop.
 */
internal class UiWindowMutationQueue(
    private val isOnUiThread: () -> Boolean,
    private val wakeUiThread: () -> Unit,
    private val canRun: () -> Boolean,
    private val isClosed: () -> Boolean,
    /** Runs before each mutation; applies a resize that arrived while [canRun] was false. */
    private val beforeEach: () -> Unit,
    private val onException: (Throwable) -> Unit,
) {
    private val pending = ConcurrentLinkedQueue<() -> Unit>()
    private var flushing = false

    fun submit(mutation: () -> Unit) {
        pending.add(mutation)
        if (isOnUiThread()) flush() else wakeUiThread()
    }

    fun hasPending(): Boolean = pending.isNotEmpty()

    fun flush() {
        if (flushing) return
        flushing = true
        try {
            var remaining = pending.size
            while (canRun() && !isClosed()) {
                beforeEach()
                if (isClosed() || remaining-- == 0) return
                val mutation = pending.poll() ?: return
                try {
                    mutation()
                } catch (t: Throwable) {
                    onException(t)
                }
            }
        } finally {
            flushing = false
        }
    }
}
