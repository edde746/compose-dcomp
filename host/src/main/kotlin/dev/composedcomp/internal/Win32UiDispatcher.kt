package dev.composedcomp.internal

import androidx.compose.ui.platform.PlatformOutOfFrameExecutor
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import java.util.TreeSet
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal class Win32UiDispatcher(
    private val uiThreadId: Long,
    private val wakeWindow: () -> Unit,
) : CoroutineDispatcher(), Delay {

    private class DelayedTask(
        val deadlineNanos: Long,
        val seq: Long,
        @Volatile var action: (() -> Unit)?,
        private val onCancel: (DelayedTask) -> Unit,
    ) : Comparable<DelayedTask>, DisposableHandle {
        @Volatile
        var cancelled: Boolean = false

        override fun compareTo(other: DelayedTask): Int {
            if (this === other) return 0
            // Signed difference avoids System.nanoTime() wraparound bugs
            val diff = deadlineNanos - other.deadlineNanos
            return when {
                diff < 0L -> -1
                diff > 0L -> 1
                else -> seq.compareTo(other.seq)
            }
        }

        override fun dispose() {
            if (!cancelled) {
                cancelled = true
                action = null
                onCancel(this)
            }
        }
    }

    private val immediateQueue = ConcurrentLinkedQueue<Runnable>()
    private val immediateSize = AtomicInteger(0)
    private val delayedLock = Any()
    private val delayedSet = TreeSet<DelayedTask>()
    private val seqGen = AtomicLong(0L)
    private val wakePending = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    @Volatile
    private var draining = false

    fun isOnUiThread(): Boolean = Thread.currentThread().threadId() == uiThreadId

    fun shutdown() {
        closed.set(true)
        immediateQueue.clear()
        immediateSize.set(0)
        synchronized(delayedLock) {
            for (t in delayedSet) {
                t.cancelled = true
                t.action = null
            }
            delayedSet.clear()
        }
    }

    private fun requestWake() {
        if (closed.get()) return
        if (draining && isOnUiThread()) return
        if (wakePending.compareAndSet(false, true)) {
            if (!closed.get()) {
                wakeWindow()
            }
        }
    }

    fun clearWakeFlag() {
        wakePending.set(false)
    }

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (closed.get()) return
        immediateQueue.add(block)
        immediateSize.incrementAndGet()
        requestWake()
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val handle = scheduleDelayed(timeMillis) {
            with(continuation) { resumeUndispatched(Unit) }
        }
        continuation.invokeOnCancellation { handle.dispose() }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
        scheduleDelayed(timeMillis) { block.run() }

    private fun scheduleDelayed(timeMillis: Long, action: () -> Unit): DisposableHandle {
        if (closed.get()) return NOOP_HANDLE
        // Guard Long overflow on delay(Long.MAX_VALUE) / Duration.INFINITE (> ~106 years -> effectively never fires)
        if (timeMillis >= MAX_SAFE_DELAY_MS) {
            return NOOP_HANDLE
        }
        val delayNanos = timeMillis.coerceAtLeast(0L) * 1_000_000L
        val deadline = System.nanoTime() + delayNanos
        val task = DelayedTask(deadline, seqGen.incrementAndGet(), action) { t ->
            synchronized(delayedLock) {
                delayedSet.remove(t)
            }
        }
        synchronized(delayedLock) {
            if (closed.get()) return NOOP_HANDLE
            delayedSet.add(task)
        }
        requestWake()
        return task
    }

    fun hasReadyWork(): Boolean {
        if (!immediateQueue.isEmpty()) return true
        val now = System.nanoTime()
        synchronized(delayedLock) {
            while (delayedSet.isNotEmpty()) {
                val head = delayedSet.first()
                if (head.cancelled) {
                    delayedSet.pollFirst()
                    continue
                }
                return (head.deadlineNanos - now) <= 0L
            }
            return false
        }
    }

    fun nextTimeoutMillis(maxWaitMs: Long = 1000L): Int {
        if (!immediateQueue.isEmpty()) return 0
        val now = System.nanoTime()
        synchronized(delayedLock) {
            while (delayedSet.isNotEmpty()) {
                val head = delayedSet.first()
                if (head.cancelled) {
                    delayedSet.pollFirst()
                    continue
                }
                val remNanos = head.deadlineNanos - now
                if (remNanos <= 0L) return 0
                val remMs = (remNanos + 999_999L) / 1_000_000L
                return remMs.coerceAtMost(maxWaitMs).toInt()
            }
            return maxWaitMs.toInt()
        }
    }

    /**
     * Drains up to one bounded wave of immediate and due delayed tasks so tight `yield()` loops
     * never starve Win32 message dispatch or frame presentation.
     */
    fun drainDueTasks(onException: (Throwable) -> Unit): Boolean {
        var ranAny = false
        draining = true
        try {
            clearWakeFlag()

            // 1. Drain current snapshot wave of immediate tasks (plus modest secondary follow-ups)
            var budget = immediateSize.get().coerceAtLeast(1).coerceAtMost(MAX_IMMEDIATE_PER_DRAIN)
            while (budget > 0) {
                val task = immediateQueue.poll() ?: break
                immediateSize.decrementAndGet()
                budget--
                ranAny = true
                try {
                    task.run()
                } catch (t: Throwable) {
                    onException(t)
                }
            }

            // 2. Drain all delayed tasks due as of `now`
            val now = System.nanoTime()
            var delayedBudget = MAX_DELAYED_PER_DRAIN
            while (delayedBudget > 0) {
                val next = synchronized(delayedLock) {
                    var head = if (delayedSet.isNotEmpty()) delayedSet.first() else null
                    while (head != null && head.cancelled) {
                        delayedSet.pollFirst()
                        head = if (delayedSet.isNotEmpty()) delayedSet.first() else null
                    }
                    if (head != null && (head.deadlineNanos - now) <= 0L) delayedSet.pollFirst() else null
                } ?: break
                delayedBudget--

                val fn = next.action
                next.action = null
                if (!next.cancelled && fn != null) {
                    ranAny = true
                    try {
                        fn()
                    } catch (t: Throwable) {
                        onException(t)
                    }
                }
            }
        } finally {
            draining = false
        }
        return ranAny
    }

    private companion object {
        // ~106 years in ms (well below Long.MAX_VALUE / 1_000_000L to avoid signed nanoTime overflow)
        const val MAX_SAFE_DELAY_MS: Long = Long.MAX_VALUE / 4_000_000L
        const val MAX_IMMEDIATE_PER_DRAIN: Int = 512
        const val MAX_DELAYED_PER_DRAIN: Int = 256
        val NOOP_HANDLE: DisposableHandle = DisposableHandle {}
    }
}

internal class Win32OutOfFrameExecutor(
    private val dispatcher: Win32UiDispatcher,
    private val onException: (Throwable) -> Unit,
) : PlatformOutOfFrameExecutor {

    private val queue = ArrayDeque<() -> Unit>()
    @Volatile
    private var disposed = false
    private var draining = false

    override val hasWorkScheduled: Boolean
        get() {
            check(dispatcher.isOnUiThread()) { "Win32OutOfFrameExecutor must be accessed on the Win32 UI thread" }
            return queue.isNotEmpty()
        }

    override fun schedule(block: () -> Unit) {
        check(dispatcher.isOnUiThread()) { "Win32OutOfFrameExecutor must be called on the Win32 UI thread" }
        if (disposed) return
        val wasEmpty = queue.isEmpty()
        queue.addLast(block)
        if (wasEmpty && !draining) {
            dispatcher.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable { drain() })
        }
    }

    fun drain() {
        check(dispatcher.isOnUiThread()) { "Win32OutOfFrameExecutor.drain must be called on the Win32 UI thread" }
        if (disposed || draining) return
        draining = true
        try {
            while (!disposed && queue.isNotEmpty()) {
                val task = queue.removeFirst()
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
        check(dispatcher.isOnUiThread()) { "Win32OutOfFrameExecutor.dispose must be called on the Win32 UI thread" }
        disposed = true
        queue.clear()
    }
}
