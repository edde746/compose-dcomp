package dev.composedcomp.internal

/**
 * Single strictly ordered UI-thread FIFO queue for native window mutations.
 *
 * Guarantees:
 * - Off-UI-thread submissions marshal onto the UI thread and enter this same queue.
 * - On the UI thread, a mutation runs inline only when the queue is empty, not currently draining,
 *   and either [deferIfUnsafe] is false or [isUnsafeNow] is false. Whenever earlier mutations are
 *   still queued, later submissions always append in FIFO order so inline setters can never
 *   overtake deferred ones.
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
    private val pending = ArrayDeque<() -> Unit>()
    private var draining = false

    fun hasPending(): Boolean = synchronized(pending) { pending.isNotEmpty() }

    fun clear() {
        synchronized(pending) {
            pending.clear()
        }
    }

    fun submit(deferIfUnsafe: Boolean = false, action: () -> Unit) {
        if (isClosed()) {
            clear()
            return
        }
        if (!isOnUiThread()) {
            dispatchToUiThread {
                if (isClosed()) {
                    clear()
                } else {
                    submit(deferIfUnsafe = deferIfUnsafe, action = action)
                    flushIfSafe()
                }
            }
            return
        }

        val runInline: Boolean
        synchronized(pending) {
            if (isClosed()) {
                pending.clear()
                return
            }
            val canRunInline = !draining && pending.isEmpty() && !(deferIfUnsafe && isUnsafeNow())
            if (canRunInline) {
                runInline = true
            } else {
                pending.addLast(action)
                runInline = false
            }
        }
        if (runInline) {
            action()
        }
    }

    fun flushIfSafe() {
        if (!isOnUiThread() || draining || isUnsafeNow()) return
        if (isClosed()) {
            clear()
            return
        }
        draining = true
        try {
            while (!isUnsafeNow()) {
                val next = synchronized(pending) {
                    if (isClosed()) {
                        pending.clear()
                        null
                    } else if (pending.isEmpty()) {
                        null
                    } else {
                        pending.removeFirst()
                    }
                } ?: break
                try {
                    next()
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
    }
}
