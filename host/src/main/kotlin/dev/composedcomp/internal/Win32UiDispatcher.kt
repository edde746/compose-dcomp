package dev.composedcomp.internal

import androidx.compose.ui.platform.PlatformOutOfFrameExecutor
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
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

    private class ImmediateTask(
        val context: CoroutineContext,
        val block: Runnable,
    )

    private class DelayedTask(
        val deadlineNanos: Long,
        val seq: Long,
        @Volatile var action: (() -> Unit)?,
        val onShutdown: ((CancellationException) -> Unit)?,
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

    private val immediateQueue = ConcurrentLinkedQueue<ImmediateTask>()
    private val immediateSize = AtomicInteger(0)
    private val delayedLock = Any()
    private val delayedSet = TreeSet<DelayedTask>()
    private val seqGen = AtomicLong(0L)
    private val wakePending = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    @Volatile
    private var draining = false

    fun isOnUiThread(): Boolean = Thread.currentThread().threadId() == uiThreadId

    private class UiCall<T>(val orElse: T) {
        val result = java.util.concurrent.CompletableFuture<T>()
        fun answerOrElse() {
            result.complete(orElse)
        }
    }

    // Synchronous calls from other threads not answered yet; null once the window's work stopped (stopCalls).
    private var pendingCalls: MutableSet<UiCall<*>>? = HashSet()
    private val callsLock = Any()

    /**
     * Runs [block] on the UI thread and returns its result, blocking the calling thread (directly when already on it).
     * Once the window's native work stopped ([stopCalls]), [orElse] at once, and a call still waiting gets [orElse]
     * then: a caller never waits on a window that's ending, whatever thread answers. The caller holds no lock the UI
     * thread may need while it waits.
     */
    fun <T> callOnUiThread(orElse: T, block: () -> T): T {
        if (isOnUiThread()) return block()
        val call = UiCall(orElse)
        synchronized(callsLock) {
            val pending = pendingCalls ?: return orElse
            pending += call
        }
        dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable {
            if (call.result.isDone) return@Runnable
            try {
                call.result.complete(block())
            } catch (t: Throwable) {
                call.result.completeExceptionally(t)
            }
        })
        var interrupted = false
        try {
            while (true) {
                try {
                    return call.result.get()
                } catch (_: InterruptedException) {
                    interrupted = true
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw e.cause ?: e
                }
            }
        } finally {
            synchronized(callsLock) { pendingCalls?.remove(call) }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /**
     * The window's native work stopped (lost, failed or closing): waiting [callOnUiThread] callers get their fallback
     * now, later ones at once. Called on the UI thread before anything that may wait for another thread (the app's
     * close handling, disposal joining its workers).
     */
    fun stopCalls() {
        val pending = synchronized(callsLock) {
            val p = pendingCalls
            pendingCalls = null
            p
        } ?: return
        for (call in pending) call.answerOrElse()
    }

    private fun rejectTask(context: CoroutineContext, block: Runnable, cause: CancellationException) {
        // Coroutines always carry a Job in their context: cancel and hand off to Dispatchers.Default so
        // waiting callers receive CancellationException instead of hanging forever. Plain UI-thread
        // Runnables with EmptyCoroutineContext (no Job) are safely dropped once the window is closed.
        if (context[Job] != null) {
            context.cancel(cause)
            Dispatchers.Default.dispatch(context, block)
        }
    }

    fun shutdown() {
        stopCalls()
        if (!closed.compareAndSet(false, true)) return
        val cause = CancellationException("DirectComposition window closed")
        while (true) {
            val task = immediateQueue.poll() ?: break
            immediateSize.decrementAndGet()
            rejectTask(task.context, task.block, cause)
        }
        val pendingDelayed = synchronized(delayedLock) {
            val snapshot = delayedSet.toList()
            for (t in snapshot) {
                t.cancelled = true
                t.action = null
            }
            delayedSet.clear()
            snapshot
        }
        for (t in pendingDelayed) {
            t.onShutdown?.invoke(cause)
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
        if (closed.get()) {
            rejectTask(context, block, CancellationException("DirectComposition window closed"))
            return
        }
        immediateQueue.add(ImmediateTask(context, block))
        immediateSize.incrementAndGet()
        if (closed.get()) {
            val cause = CancellationException("DirectComposition window closed")
            while (true) {
                val task = immediateQueue.poll() ?: break
                immediateSize.decrementAndGet()
                rejectTask(task.context, task.block, cause)
            }
            return
        }
        requestWake()
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val handle = scheduleDelayed(
            timeMillis = timeMillis,
            action = { with(continuation) { resumeUndispatched(Unit) } },
            onShutdown = { cause -> continuation.cancel(cause) },
        )
        if (handle == null) {
            continuation.cancel(CancellationException("DirectComposition window closed"))
            return
        }
        continuation.invokeOnCancellation { handle.dispose() }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val handle = scheduleDelayed(
            timeMillis = timeMillis,
            action = { block.run() },
            onShutdown = { cause -> rejectTask(context, block, cause) },
        )
        if (handle == null) {
            rejectTask(context, block, CancellationException("DirectComposition window closed"))
            return NOOP_HANDLE
        }
        return handle
    }

    private fun scheduleDelayed(
        timeMillis: Long,
        action: () -> Unit,
        onShutdown: ((CancellationException) -> Unit)?,
    ): DisposableHandle? {
        if (closed.get()) return null
        // Guard Long overflow on delay(Long.MAX_VALUE) / Duration.INFINITE (> ~106 years -> effectively never fires)
        if (timeMillis >= MAX_SAFE_DELAY_MS) {
            return NOOP_HANDLE
        }
        val delayNanos = timeMillis.coerceAtLeast(0L) * 1_000_000L
        val deadline = System.nanoTime() + delayNanos
        val task = DelayedTask(deadline, seqGen.incrementAndGet(), action, onShutdown) { t ->
            synchronized(delayedLock) {
                delayedSet.remove(t)
            }
        }
        synchronized(delayedLock) {
            if (closed.get()) return null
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

    /** How long the UI thread may wait for work: 0 when work is ready, -1 with nothing due (until a post's wake). */
    fun nextWaitNanos(): Long {
        if (!immediateQueue.isEmpty()) return 0L
        synchronized(delayedLock) {
            while (delayedSet.isNotEmpty()) {
                val head = delayedSet.first()
                if (head.cancelled) {
                    delayedSet.pollFirst()
                    continue
                }
                return (head.deadlineNanos - System.nanoTime()).coerceAtLeast(0L)
            }
            return -1L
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
                    task.block.run()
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
