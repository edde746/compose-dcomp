package dev.composedcomp.internal

/**
 * Single strictly ordered, non-reentrant FIFO queue for native window mutations.
 *
 * Guarantees:
 * - Every mutation (off-UI-thread, deferred, and inline UI-thread) appends under one lock in
 *   exact submission order, so cross-thread and UI-thread work never reorder.
 * - [submit] with a `beforeEnqueue` hook executes state/generation updates and appends the
 *   resulting queue entry inside the same critical section, so concurrent producers cannot
 *   observe a state/generation transition out of order with its queued action.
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

    fun submit(deferIfUnsafe: Boolean = false, action: () -> Unit): Boolean =
        submit(
            deferIfUnsafe = deferIfUnsafe,
            beforeEnqueue = {},
            action = { action() },
        )

    /**
     * Atomically executes [beforeEnqueue] and appends [action] to the FIFO queue under the
     * queue's monitor, guaranteeing strict cross-thread ordering between state/generation
     * publication and queue placement.
     *
     * Returns `true` if the mutation was accepted, or `false` if the window is already closed.
     */
    fun <T> submit(
        deferIfUnsafe: Boolean = false,
        beforeEnqueue: () -> T,
        action: (T) -> Unit,
    ): Boolean {
        if (isClosed()) {
            clear()
            return false
        }
        val onUi = isOnUiThread()
        var needPostDrain = false
        var canStartDrain = false
        synchronized(pending) {
            if (isClosed()) {
                pending.clear()
                drainPosted = false
                return false
            }
            val token = beforeEnqueue()
            pending.addLast(QueuedMutation(deferIfUnsafe = deferIfUnsafe) { action(token) })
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
        return true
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
            } finally {
                if (isClosed()) {
                    clear()
                }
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
