package dev.composedcomp.internal

/**
 * Single strictly ordered, non-reentrant FIFO queue for native window mutations.
 *
 * Guarantees:
 * - Every mutation (off-UI-thread, deferred, and inline UI-thread) appends under one lock in
 *   exact submission order, so cross-thread and UI-thread work never reorder.
 * - All executions run through a single non-reentrant drain (`draining = true`). A mutation
 *   submitted while another mutation is actively executing (e.g. `isVisible = false` inside an
 *   `onFramePresented` callback fired during `applyVisibleState(true)`) is queued behind the
 *   active mutation and never runs re-entrantly inside it.
 * - [flushIfSafe] runs queued mutations in FIFO order at the outermost safe dispatch/frame exit,
 *   before the next input event in the same native dispatch batch can be delivered (preserving
 *   press-initiated move/resize/menu gesture serials).
 * - Once [isClosed] returns true, pending mutations are dropped and new submissions are ignored.
 */
internal class UiWindowMutationQueue(
    private val isOnUiThread: () -> Boolean,
    private val dispatchToUiThread: (() -> Unit) -> Unit,
    private val isUnsafeNow: () -> Boolean,
    private val isClosed: () -> Boolean,
    private val onException: (Throwable) -> Unit,
) {
    private data class QueuedMutation(
        val deferIfUnsafe: Boolean,
        val action: () -> Unit,
    )

    private val pending = ArrayDeque<QueuedMutation>()
    private var draining = false
    private var drainPosted = false

    fun hasPending(): Boolean = synchronized(pending) { pending.isNotEmpty() }

    fun clear() {
        synchronized(pending) {
            pending.clear()
            drainPosted = false
        }
    }

    fun submit(deferIfUnsafe: Boolean = false, action: () -> Unit) {
        if (isClosed()) {
            clear()
            return
        }
        val onUi = isOnUiThread()
        var needPostDrain = false
        var canStartDrain = false
        synchronized(pending) {
            if (isClosed()) {
                pending.clear()
                drainPosted = false
                return
            }
            pending.addLast(QueuedMutation(deferIfUnsafe = deferIfUnsafe, action = action))
            if (onUi) {
                val head = pending.first()
                canStartDrain = !draining && !(head.deferIfUnsafe && isUnsafeNow())
            } else if (!drainPosted) {
                drainPosted = true
                needPostDrain = true
            }
        }
        if (needPostDrain) {
            dispatchToUiThread {
                synchronized(pending) {
                    drainPosted = false
                }
                flushIfSafe()
            }
        } else if (canStartDrain) {
            flushIfSafe()
        }
    }

    fun flushIfSafe(): Boolean {
        if (!isOnUiThread() || draining) return false
        if (isClosed()) {
            clear()
            return false
        }
        var ranAny = false
        while (true) {
            draining = true
            try {
                while (true) {
                    val next = synchronized(pending) {
                        if (isClosed()) {
                            pending.clear()
                            drainPosted = false
                            null
                        } else if (pending.isEmpty()) {
                            null
                        } else {
                            val head = pending.first()
                            if (head.deferIfUnsafe && isUnsafeNow()) {
                                null
                            } else {
                                pending.removeFirst()
                            }
                        }
                    } ?: break
                    ranAny = true
                    try {
                        next.action()
                    } catch (t: Throwable) {
                        onException(t)
                    }
                }
                if (isClosed()) {
                    clear()
                }
            } finally {
                draining = false
            }
            val moreReady = synchronized(pending) {
                !isClosed() && pending.isNotEmpty() && !(pending.first().deferIfUnsafe && isUnsafeNow())
            }
            if (!moreReady) break
        }
        return ranAny
    }
}
