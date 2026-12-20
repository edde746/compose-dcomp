package dev.composedcomp.internal

/**
 * Atomic snapshot of the latest visibility request and its monotonic generation.
 *
 * Published exclusively inside [UiWindowMutationQueue]'s lock in the same critical section that
 * appends the corresponding queue entry, guaranteeing that:
 * 1. Concurrent show/hide/bringToFront callers on background and UI threads can never split
 *    visibility publication from generation assignment or reorder them relative to queue entries.
 * 2. Any superseded action (`generation != current.generation` or `requestedVisible` mismatch)
 *    is ignored consistently, while the latest non-superseded action is guaranteed to follow in
 *    the queue and reconcile both native visibility and Compose state.
 */
internal data class VisibilitySnapshot(
    val requestedVisible: Boolean,
    val generation: Long,
)

internal class WindowVisibilityCoordinator(
    private val queue: UiWindowMutationQueue,
    private val isClosed: () -> Boolean,
) {
    @Volatile
    private var current: VisibilitySnapshot = VisibilitySnapshot(
        requestedVisible = false,
        generation = 0L,
    )

    fun snapshot(): VisibilitySnapshot = current

    fun isCurrent(wantVisible: Boolean, expectedGeneration: Long): Boolean {
        if (isClosed()) return false
        val snap = current
        return snap.requestedVisible == wantVisible && snap.generation == expectedGeneration
    }

    /**
     * Atomically publishes the visibility transition and enqueues [apply] under [queue]'s lock.
     *
     * Every hide request and every hidden->visible transition advances [VisibilitySnapshot.generation],
     * superseding all earlier queued visibility/activation actions. Consecutive visible requests
     * share the same visible generation so `show` + `bringToFront` in either order both execute.
     */
    fun requestVisible(
        wantVisible: Boolean,
        apply: (wantVisible: Boolean, expectedGeneration: Long) -> Unit,
    ): Boolean = queue.submit(
        deferIfUnsafe = true,
        beforeEnqueue = {
            val prev = current
            val next = if (!wantVisible || !prev.requestedVisible) {
                VisibilitySnapshot(requestedVisible = wantVisible, generation = prev.generation + 1L)
            } else {
                prev
            }
            current = next
            next
        },
        action = { ticket ->
            if (isCurrent(ticket.requestedVisible, ticket.generation)) {
                apply(ticket.requestedVisible, ticket.generation)
            }
        },
    )

    /**
     * Atomically ensures visibility is requested (advancing generation only if transitioning from
     * hidden -> visible) and enqueues [apply] under [queue]'s lock. Any intervening hide or close
     * supersedes the activation before or after showing.
     */
    fun requestBringToFront(
        token: String?,
        apply: (token: String?, expectedGeneration: Long) -> Unit,
    ): Boolean = queue.submit(
        deferIfUnsafe = true,
        beforeEnqueue = {
            val prev = current
            val next = if (!prev.requestedVisible) {
                VisibilitySnapshot(requestedVisible = true, generation = prev.generation + 1L)
            } else {
                prev
            }
            current = next
            next
        },
        action = { ticket ->
            if (isCurrent(wantVisible = true, expectedGeneration = ticket.generation)) {
                apply(token, ticket.generation)
            }
        },
    )
}
