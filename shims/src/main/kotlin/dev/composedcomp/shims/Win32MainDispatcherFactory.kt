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
        val continuation: CancellableContinuation<Unit>,
        @Volatile var cancelled: Boolean = false,
    )

    private class PendingTimeout(
        val deadlineNanos: Long,
        val block: Runnable,
        val context: CoroutineContext,
        @Volatile var cancelled: Boolean = false,
        @Volatile var delegate: DisposableHandle? = null,
    ) : DisposableHandle {
        override fun dispose() {
            cancelled = true
            delegate?.dispose()
        }
    }

    private val lock = Any()
    private val immediate = ArrayDeque<Pair<CoroutineContext, Runnable>>()
    private val delayed = ArrayList<PendingDelay>()
    private val timeouts = ArrayList<PendingTimeout>()

    fun dispatchOrEnqueue(context: CoroutineContext, block: Runnable) {
        val target = synchronized(lock) {
            val live = Win32RuntimeHooks.uiDispatcher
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
        val target = synchronized(lock) {
            val live = Win32RuntimeHooks.uiDispatcher
            if (live != null) {
                live
            } else {
                val clampedMs = timeMillis.coerceAtLeast(0L).coerceAtMost(MAX_SAFE_DELAY_MS)
                val entry = PendingDelay(System.nanoTime() + clampedMs * 1_000_000L, continuation)
                delayed.add(entry)
                continuation.invokeOnCancellation {
                    entry.cancelled = true
                    synchronized(lock) { delayed.remove(entry) }
                }
                null
            }
        }
        if (target != null) {
            val uiDelay = target as? Delay
            if (uiDelay != null) {
                uiDelay.scheduleResumeAfterDelay(timeMillis, continuation)
            } else {
                target.dispatch(continuation.context, Runnable {
                    if (continuation.isActive) {
                        with(continuation) { target.resumeUndispatched(Unit) }
                    }
                })
            }
        }
    }

    fun invokeOnTimeoutOrEnqueue(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val target = synchronized(lock) {
            val live = Win32RuntimeHooks.uiDispatcher
            if (live != null) {
                live
            } else {
                val clampedMs = timeMillis.coerceAtLeast(0L).coerceAtMost(MAX_SAFE_DELAY_MS)
                val entry = PendingTimeout(System.nanoTime() + clampedMs * 1_000_000L, block, context)
                timeouts.add(entry)
                return entry
            }
        }
        val uiDelay = target as? Delay
        return if (uiDelay != null) {
            uiDelay.invokeOnTimeout(timeMillis, block, context)
        } else {
            target.dispatch(context, block)
            DisposableHandle {}
        }
    }

    fun attach(dispatcher: CoroutineDispatcher) {
        val flushedImmediate: List<Pair<CoroutineContext, Runnable>>
        val flushedDelayed: List<PendingDelay>
        val flushedTimeouts: List<PendingTimeout>
        synchronized(lock) {
            Win32RuntimeHooks.uiDispatcher = dispatcher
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
        val uiDelay = dispatcher as? Delay
        for (entry in flushedDelayed) {
            if (entry.cancelled || !entry.continuation.isActive) continue
            val remMs = ((entry.deadlineNanos - now) / 1_000_000L).coerceAtLeast(0L)
            if (uiDelay != null) {
                uiDelay.scheduleResumeAfterDelay(remMs, entry.continuation)
            } else {
                dispatcher.dispatch(entry.continuation.context, Runnable {
                    if (entry.continuation.isActive) {
                        with(entry.continuation) { dispatcher.resumeUndispatched(Unit) }
                    }
                })
            }
        }

        for (entry in flushedTimeouts) {
            if (entry.cancelled) continue
            val remMs = ((entry.deadlineNanos - now) / 1_000_000L).coerceAtLeast(0L)
            if (uiDelay != null) {
                val handle = uiDelay.invokeOnTimeout(remMs, entry.block, entry.context)
                entry.delegate = handle
                if (entry.cancelled) {
                    handle.dispose()
                }
            } else {
                dispatcher.dispatch(entry.context, entry.block)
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
        return !(Win32RuntimeHooks.isOnUiThread?.invoke() ?: false)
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
