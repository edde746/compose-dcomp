package dev.composedcomp.shims

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.internal.MainDispatcherFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * High-priority zero-AWT [MainDispatcherFactory] registered via `META-INF/services`.
 *
 * Outranks `kotlinx-coroutines-swing`'s `SwingDispatcherFactory` (priority 0) so `Dispatchers.Main`
 * and Compose's `FontListFontFamilyTypefaceAdapter` always dispatch onto the native UI thread
 * and never initialize `javax.swing.SwingUtilities` / AWT EDT.
 *
 * Work dispatched onto `Dispatchers.Main` before a window exists is buffered in FIFO order and
 * flushed directly onto the real UI thread as soon as [Win32RuntimeHooks.attachUiDispatcher] runs.
 */
@OptIn(InternalCoroutinesApi::class)
public class Win32MainDispatcherFactory : MainDispatcherFactory {
    override val loadPriority: Int
        get() = 1000

    override fun createDispatcher(allFactories: List<MainDispatcherFactory>): MainCoroutineDispatcher =
        Win32MainCoroutineDispatcher(invokeImmediately = false)

    override fun hintOnError(): String = "compose-dcomp zero-AWT UI thread dispatcher"
}

@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal object PreWindowMainQueue {
    private const val MAX_SAFE_DELAY_MS: Long = Long.MAX_VALUE / 4_000_000L

    private class PendingDelay(
        val deadlineNanos: Long,
        val infinite: Boolean,
        val continuation: CancellableContinuation<Unit>,
    ) {
        val completed = AtomicBoolean(false)
        @Volatile
        var delegate: DisposableHandle? = null

        fun cancelFromContinuation(queueLock: Any, delayedList: MutableList<PendingDelay>) {
            completed.set(true)
            val handle = synchronized(queueLock) {
                delayedList.remove(this)
                val h = delegate
                delegate = null
                h
            }
            handle?.dispose()
        }
    }

    private class PendingTimeout(
        val deadlineNanos: Long,
        val infinite: Boolean,
        val block: Runnable,
        val context: CoroutineContext,
        private val queueLock: Any,
        private val timeoutList: MutableList<PendingTimeout>,
    ) : DisposableHandle {
        val disposed = AtomicBoolean(false)
        @Volatile
        var delegate: DisposableHandle? = null

        override fun dispose() {
            disposed.set(true)
            val handle = synchronized(queueLock) {
                timeoutList.remove(this)
                val h = delegate
                delegate = null
                h
            }
            handle?.dispose()
        }
    }

    private val lock = Any()
    private var attaching = false
    private val immediate = ArrayDeque<Pair<CoroutineContext, Runnable>>()
    private val delayed = ArrayList<PendingDelay>()
    private val timeouts = ArrayList<PendingTimeout>()

    fun canExecuteImmediately(): Boolean {
        val ready = synchronized(lock) { !attaching && Win32RuntimeHooks.uiDispatcher != null }
        return ready && (Win32RuntimeHooks.isOnUiThread?.invoke() ?: false)
    }

    fun dispatchOrEnqueue(context: CoroutineContext, block: Runnable) {
        val target = synchronized(lock) {
            val live = if (!attaching) Win32RuntimeHooks.uiDispatcher else null
            if (live != null) {
                live
            } else {
                immediate.addLast(context to block)
                null
            }
        }
        target?.dispatch(context, block)
    }

    fun scheduleDelayOrEnqueue(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        if (!continuation.isActive) return
        var pending: PendingDelay? = null
        val target = synchronized(lock) {
            val live = if (!attaching) Win32RuntimeHooks.uiDispatcher else null
            if (live != null) {
                live
            } else {
                val infinite = timeMillis >= MAX_SAFE_DELAY_MS
                val clampedMs = timeMillis.coerceAtLeast(0L).coerceAtMost(MAX_SAFE_DELAY_MS)
                val entry = PendingDelay(
                    deadlineNanos = if (infinite) 0L else System.nanoTime() + clampedMs * 1_000_000L,
                    infinite = infinite,
                    continuation = continuation,
                )
                delayed.add(entry)
                pending = entry
                null
            }
        }
        if (target != null) {
            val uiDelay = target as? Delay
                ?: throw IllegalStateException(
                    "Attached UI dispatcher ${target::class.java.name} must implement kotlinx.coroutines.Delay"
                )
            uiDelay.scheduleResumeAfterDelay(timeMillis, continuation)
        } else {
            val entry = pending ?: return
            // Single cancellation owner for this continuation across pre-attach and post-attach states.
            continuation.invokeOnCancellation {
                entry.cancelFromContinuation(lock, delayed)
            }
        }
    }

    fun invokeOnTimeoutOrEnqueue(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val target = synchronized(lock) {
            val live = if (!attaching) Win32RuntimeHooks.uiDispatcher else null
            if (live != null) {
                live
            } else {
                val infinite = timeMillis >= MAX_SAFE_DELAY_MS
                val clampedMs = timeMillis.coerceAtLeast(0L).coerceAtMost(MAX_SAFE_DELAY_MS)
                val entry = PendingTimeout(
                    deadlineNanos = if (infinite) 0L else System.nanoTime() + clampedMs * 1_000_000L,
                    infinite = infinite,
                    block = block,
                    context = context,
                    queueLock = lock,
                    timeoutList = timeouts,
                )
                timeouts.add(entry)
                return entry
            }
        }
        val uiDelay = target as? Delay
            ?: throw IllegalStateException(
                "Attached UI dispatcher ${target::class.java.name} must implement kotlinx.coroutines.Delay"
            )
        return uiDelay.invokeOnTimeout(timeMillis, block, context)
    }

    fun attach(dispatcher: CoroutineDispatcher) {
        val uiDelay = dispatcher as? Delay
            ?: throw IllegalArgumentException(
                "Attached UI dispatcher ${dispatcher::class.java.name} must implement kotlinx.coroutines.Delay"
            )
        synchronized(lock) {
            check(!attaching) { "Concurrent attachUiDispatcher call detected" }
            attaching = true
        }
        var published = false
        try {
            while (true) {
                val flushedImmediate: List<Pair<CoroutineContext, Runnable>>
                val flushedDelayed: List<PendingDelay>
                val flushedTimeouts: List<PendingTimeout>
                synchronized(lock) {
                    if (immediate.isEmpty() && delayed.isEmpty() && timeouts.isEmpty()) {
                        // Publish only after every buffered task has been enqueued onto `dispatcher`
                        // in strict FIFO order so concurrent callers cannot overtake earlier work.
                        Win32RuntimeHooks.uiDispatcher = dispatcher
                        attaching = false
                        published = true
                        return
                    }
                    flushedImmediate = immediate.toList()
                    immediate.clear()
                    flushedDelayed = delayed.toList()
                    delayed.clear()
                    flushedTimeouts = timeouts.toList()
                    timeouts.clear()
                }

                for ((ctx, block) in flushedImmediate) {
                    dispatcher.dispatch(ctx, block)
                }

                val now = System.nanoTime()
                for (entry in flushedDelayed) {
                    if (entry.completed.get() || !entry.continuation.isActive) continue
                    val remMs = if (entry.infinite) {
                        Long.MAX_VALUE
                    } else {
                        ((entry.deadlineNanos - now) / 1_000_000L).coerceAtLeast(0L)
                    }
                    // Use invokeOnTimeout rather than scheduleResumeAfterDelay so the continuation's
                    // single invokeOnCancellation handler is never registered twice.
                    val handle = uiDelay.invokeOnTimeout(
                        remMs,
                        Runnable {
                            if (entry.completed.compareAndSet(false, true) && entry.continuation.isActive) {
                                entry.delegate = null
                                with(entry.continuation) { dispatcher.resumeUndispatched(Unit) }
                            }
                        },
                        entry.continuation.context,
                    )
                    val disposeNow = synchronized(lock) {
                        if (entry.completed.get()) {
                            true
                        } else {
                            entry.delegate = handle
                            false
                        }
                    }
                    if (disposeNow) {
                        handle.dispose()
                    }
                }

                for (entry in flushedTimeouts) {
                    if (entry.disposed.get()) continue
                    val remMs = if (entry.infinite) {
                        Long.MAX_VALUE
                    } else {
                        ((entry.deadlineNanos - now) / 1_000_000L).coerceAtLeast(0L)
                    }
                    val handle = uiDelay.invokeOnTimeout(
                        remMs,
                        Runnable {
                            if (!entry.disposed.get()) {
                                entry.delegate = null
                                entry.block.run()
                            }
                        },
                        entry.context,
                    )
                    val disposeNow = synchronized(lock) {
                        if (entry.disposed.get()) {
                            true
                        } else {
                            entry.delegate = handle
                            false
                        }
                    }
                    if (disposeNow) {
                        handle.dispose()
                    }
                }
            }
        } finally {
            if (!published) {
                synchronized(lock) {
                    attaching = false
                }
            }
        }
    }

    fun detach(previous: CoroutineDispatcher?) {
        synchronized(lock) {
            Win32RuntimeHooks.uiDispatcher = previous
        }
    }
}

@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal class Win32MainCoroutineDispatcher(
    private val invokeImmediately: Boolean,
) : MainCoroutineDispatcher(), Delay {

    private val immediateInstance: Win32MainCoroutineDispatcher by lazy {
        if (invokeImmediately) this else Win32MainCoroutineDispatcher(invokeImmediately = true)
    }

    override val immediate: MainCoroutineDispatcher
        get() = immediateInstance

    override fun isDispatchNeeded(context: CoroutineContext): Boolean {
        if (!invokeImmediately) return true
        return !PreWindowMainQueue.canExecuteImmediately()
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        PreWindowMainQueue.dispatchOrEnqueue(context, block)
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        PreWindowMainQueue.scheduleDelayOrEnqueue(timeMillis, continuation)
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
        PreWindowMainQueue.invokeOnTimeoutOrEnqueue(timeMillis, block, context)

    override fun toString(): String =
        if (invokeImmediately) "Win32MainDispatcher.immediate" else "Win32MainDispatcher"
}
