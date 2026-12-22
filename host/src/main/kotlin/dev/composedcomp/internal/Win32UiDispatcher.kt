package dev.composedcomp.internal

import androidx.compose.ui.platform.PlatformOutOfFrameExecutor
import dev.composedcomp.shims.Win32RuntimeHooks
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonDisposableHandle
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import java.util.TreeSet
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Runs coroutines on the native UI thread from the window's event loop.
 *
 * Only off-thread submissions wake the loop: work submitted on the UI thread is seen because the loop
 * re-checks [nextTimeoutMillis] before every sleep, and native WAKE events pace it inside modal loops.
 */
@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal class Win32UiDispatcher(
    private val uiThreadId: Long,
    private val wakeWindow: () -> Unit,
) : CoroutineDispatcher(), Delay {

    private class ImmediateTask(val context: CoroutineContext, val block: Runnable)

    private inner class DelayedTask(
        val deadlineNanos: Long,
        private val seq: Long,
        val action: () -> Unit,
        val onShutdown: (CancellationException) -> Unit,
    ) : Comparable<DelayedTask>, DisposableHandle {
        override fun compareTo(other: DelayedTask): Int {
            // nanoTime values may wrap, so only their difference is meaningful.
            val diff = deadlineNanos - other.deadlineNanos
            return if (diff != 0L) diff.compareTo(0L) else seq.compareTo(other.seq)
        }

        override fun dispose() {
            synchronized(lock) { delayed.remove(this) }
        }
    }

    // Guards every field below.
    private val lock = Any()
    private val immediate = ArrayDeque<ImmediateTask>()
    private val delayed = TreeSet<DelayedTask>()
    private var nextSeq = 0L
    private var closed = false

    fun isOnUiThread(): Boolean = Thread.currentThread().threadId() == uiThreadId

    private fun wakeIfOffThread() {
        if (!isOnUiThread()) wakeWindow()
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val accepted = synchronized(lock) {
            if (!closed) immediate.addLast(ImmediateTask(context, block))
            !closed
        }
        if (accepted) wakeIfOffThread() else reject(context, block, closedException())
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val handle = schedule(
            timeMillis = timeMillis,
            action = { with(continuation) { resumeUndispatched(Unit) } },
            onShutdown = { cause -> continuation.cancel(cause) },
        )
        continuation.invokeOnCancellation { handle.dispose() }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
        schedule(
            timeMillis = timeMillis,
            action = block::run,
            onShutdown = { cause -> context.cancel(cause) },
        )

    private fun schedule(
        timeMillis: Long,
        action: () -> Unit,
        onShutdown: (CancellationException) -> Unit,
    ): DisposableHandle {
        val delayNanos = timeMillis.coerceIn(0L, MAX_DELAY_MS) * 1_000_000L
        val task = synchronized(lock) {
            if (closed) null else DelayedTask(System.nanoTime() + delayNanos, nextSeq++, action, onShutdown).also(delayed::add)
        }
        if (task == null) {
            onShutdown(closedException())
            return NonDisposableHandle
        }
        wakeIfOffThread()
        return task
    }

    /** Milliseconds the loop may sleep before the next task is due, capped at [maxWaitMs]; 0 = work is ready. */
    fun nextTimeoutMillis(maxWaitMs: Long): Int = synchronized(lock) {
        if (immediate.isNotEmpty()) return 0
        val head = delayed.firstOrNull() ?: return maxWaitMs.toInt()
        val remainingNanos = head.deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0L) return 0
        ((remainingNanos + 999_999L) / 1_000_000L).coerceAtMost(maxWaitMs).toInt()
    }

    /**
     * Runs the immediate tasks queued at entry, then the delayed tasks due by then, stopping after about
     * [MAX_PASS_NANOS]. What is left, or queued meanwhile, waits for the next call in order, so neither a
     * `yield()` loop nor producers that outpace the UI thread can starve input or presentation.
     */
    fun drainDueTasks(onException: (Throwable) -> Unit): Boolean = drainDueTasks(onException, MAX_PASS_NANOS)

    private fun drainDueTasks(onException: (Throwable) -> Unit, maxNanos: Long): Boolean {
        val start = System.nanoTime()
        var ranAny = false
        fun runTask(task: () -> Unit) {
            ranAny = true
            try {
                task()
            } catch (t: Throwable) {
                onException(t)
            }
        }

        var budget = synchronized(lock) { immediate.size }
        while (budget-- > 0) {
            val task = synchronized(lock) { immediate.removeFirstOrNull() } ?: break
            runTask(task.block::run)
            if (System.nanoTime() - start >= maxNanos) break
        }

        val now = System.nanoTime()
        // At least one timer per pass, even when immediate tasks used up the time.
        do {
            val task = synchronized(lock) {
                delayed.firstOrNull()?.takeIf { it.deadlineNanos - now <= 0L }?.also(delayed::remove)
            } ?: break
            runTask(task.action)
        } while (System.nanoTime() - start < maxNanos)
        return ranAny
    }

    /**
     * Cancels pending delays and runs what that (and the already closed composition) queued, so `finally`
     * blocks of UI coroutines execute on the UI thread. Then closes the dispatcher and rejects the rest.
     */
    fun shutdown(onException: (Throwable) -> Unit) {
        check(isOnUiThread()) { "Win32UiDispatcher.shutdown must be called on the UI thread" }
        cancelDelayed()
        // Each suspension point crossed during cleanup takes one wave; coroutines that ignore
        // cancellation must not block the window from closing.
        var waves = MAX_SHUTDOWN_WAVES
        while (waves-- > 0 && drainDueTasks(onException, maxNanos = Long.MAX_VALUE)) { }

        val rejected = synchronized(lock) {
            closed = true
            immediate.toList().also { immediate.clear() }
        }
        cancelDelayed()
        val cause = closedException()
        for (task in rejected) reject(task.context, task.block, cause)
    }

    private fun cancelDelayed() {
        val tasks = synchronized(lock) { delayed.toList().also { delayed.clear() } }
        val cause = closedException()
        for (task in tasks) task.onShutdown(cause)
    }

    private fun reject(context: CoroutineContext, block: Runnable, cause: CancellationException) {
        // Dispatchers.Main outlives the window: its work waits for the next one.
        if (Win32RuntimeHooks.requeueMain(context, block)) return
        if (context[Job] != null) {
            // As kotlinx.coroutines does for rejecting executors: cancel, then let the block observe it.
            context.cancel(cause)
            Dispatchers.Default.dispatch(context, block)
        }
        // Without a Job it is a plain runOnUiThread block, which has nothing left to act on.
    }

    private fun closedException() = CancellationException("DirectComposition window closed")

    private companion object {
        // ~73 years; keeps deadline differences far from Long overflow for delay(Long.MAX_VALUE).
        const val MAX_DELAY_MS: Long = Long.MAX_VALUE / 4_000_000L
        const val MAX_SHUTDOWN_WAVES: Int = 64
        const val MAX_PASS_NANOS: Long = 4_000_000L
    }
}

internal class Win32OutOfFrameExecutor(
    private val dispatcher: Win32UiDispatcher,
    private val onException: (Throwable) -> Unit,
) : PlatformOutOfFrameExecutor {

    private val queue = ArrayDeque<() -> Unit>()
    private var disposed = false
    private var draining = false

    override val hasWorkScheduled: Boolean
        get() {
            checkUiThread()
            return queue.isNotEmpty()
        }

    override fun schedule(block: () -> Unit) {
        checkUiThread()
        if (disposed) return
        val wasEmpty = queue.isEmpty()
        queue.addLast(block)
        if (wasEmpty && !draining) {
            dispatcher.dispatch(EmptyCoroutineContext, Runnable { drain() })
        }
    }

    fun drain() {
        checkUiThread()
        if (draining) return
        draining = true
        try {
            while (true) {
                val task = queue.removeFirstOrNull() ?: break
                try {
                    task()
                } catch (t: Throwable) {
                    onException(t)
                }
            }
        } finally {
            draining = false
        }
    }

    override fun drainScheduledWorkForTest() {
        drain()
    }

    fun dispose() {
        checkUiThread()
        disposed = true
        queue.clear()
    }

    private fun checkUiThread() {
        check(dispatcher.isOnUiThread()) { "Win32OutOfFrameExecutor must be used on the UI thread" }
    }
}
