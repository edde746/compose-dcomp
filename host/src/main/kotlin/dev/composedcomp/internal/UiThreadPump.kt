package dev.composedcomp.internal

import java.util.concurrent.locks.LockSupport

/**
 * Runs the UI thread's work ([dispatcher]'s tasks and [outOfFrame]'s) without a native window to wait on, until
 * [isDone]: for an app's shutdown after its window is gone. Between tasks the thread parks until the next task is due,
 * or with nothing due until it's woken: the dispatcher's wake (and whatever makes [isDone] true) must
 * `LockSupport.unpark` it. An interrupt doesn't end the wait early (it would make every park return at once); it's
 * kept for the thread and restored when the pump returns.
 */
internal fun pumpUiThreadUntil(
    dispatcher: Win32UiDispatcher,
    outOfFrame: Win32OutOfFrameExecutor,
    isDone: () -> Boolean,
    onException: (Throwable) -> Unit,
    /** Parks the thread for up to the given nanoseconds, or with -1 until it's unparked. */
    park: (waitNanos: Long) -> Unit = { waitNanos ->
        if (waitNanos < 0L) LockSupport.park(dispatcher) else LockSupport.parkNanos(dispatcher, waitNanos)
    },
) {
    var interrupted = false
    try {
        while (!isDone()) {
            dispatcher.drainDueTasks(onException)
            outOfFrame.drain()
            // Cleared after the tasks ran (one may have used up the thread's unpark permit, say waiting on a latch)
            // and before the checks below: a post from here on wakes the park, one before it is seen by them.
            dispatcher.clearWakeFlag()
            if (isDone()) break
            val waitNanos = dispatcher.nextWaitNanos()
            if (waitNanos == 0L) continue
            if (Thread.interrupted()) interrupted = true
            park(waitNanos)
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
