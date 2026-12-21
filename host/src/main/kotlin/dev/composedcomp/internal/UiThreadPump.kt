package dev.composedcomp.internal

import java.util.concurrent.locks.LockSupport

/**
 * Runs the UI thread's work ([dispatcher]'s tasks and [outOfFrame]'s) without a native window to wait on, until
 * [isDone]: for an app's shutdown after its window is gone. The thread parks between tasks; the dispatcher's wake
 * (and whatever makes [isDone] true) must `LockSupport.unpark` it.
 */
internal fun pumpUiThreadUntil(
    dispatcher: Win32UiDispatcher,
    outOfFrame: Win32OutOfFrameExecutor,
    isDone: () -> Boolean,
    onException: (Throwable) -> Unit,
) {
    while (!isDone()) {
        dispatcher.clearWakeFlag()
        dispatcher.drainDueTasks(onException)
        outOfFrame.drain()
        if (isDone() || dispatcher.hasReadyWork()) continue
        LockSupport.parkNanos(dispatcher.nextTimeoutMillis(maxWaitMs = 250L).coerceAtLeast(1) * 1_000_000L)
    }
}
