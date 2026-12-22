package dev.composedcomp.shims

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.internal.MainDispatcherFactory
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * Zero-AWT [MainDispatcherFactory] registered via `META-INF/services`. Outranks `kotlinx-coroutines-swing`
 * (priority 0), so `Dispatchers.Main` never starts the AWT event thread.
 *
 * Work dispatched while no window exists waits in FIFO order for the next one.
 */
@OptIn(InternalCoroutinesApi::class)
public class Win32MainDispatcherFactory : MainDispatcherFactory {
    override val loadPriority: Int
        get() = 1000

    override fun createDispatcher(allFactories: List<MainDispatcherFactory>): MainCoroutineDispatcher =
        Win32MainCoroutineDispatcher(invokeImmediately = false)

    override fun hintOnError(): String = "compose-dcomp zero-AWT UI thread dispatcher"
}

internal object PreWindowMainQueue {
    private class Task(val context: CoroutineContext, val block: Runnable)

    private val lock = Any()
    private val queue = ArrayDeque<Task>()
    private var requeuedCount = 0

    fun dispatch(context: CoroutineContext, block: Runnable) {
        val target = synchronized(lock) {
            Win32RuntimeHooks.uiDispatcher.also { if (it == null) queue.addLast(Task(context, block)) }
        }
        target?.dispatch(context, block)
    }

    fun attach(dispatcher: CoroutineDispatcher) {
        // UI dispatchers only enqueue in dispatch(), so holding the lock cannot run user code, and work arriving
        // concurrently cannot overtake the backlog.
        synchronized(lock) {
            while (true) {
                val task = queue.removeFirstOrNull() ?: break
                dispatcher.dispatch(task.context, task.block)
            }
            requeuedCount = 0
            Win32RuntimeHooks.uiDispatcher = dispatcher
        }
    }

    fun detach() {
        synchronized(lock) {
            requeuedCount = 0
            Win32RuntimeHooks.uiDispatcher = null
        }
    }

    fun requeue(context: CoroutineContext, block: Runnable): Boolean {
        if (context[ContinuationInterceptor] !is Win32MainCoroutineDispatcher) return false
        val target = synchronized(lock) {
            Win32RuntimeHooks.uiDispatcher.also {
                if (it == null) queue.add(requeuedCount++, Task(context, block))
            }
        }
        target?.dispatch(context, block)
        return true
    }
}

/**
 * Deliberately not a `Delay`: coroutines then uses its default timer and resumes through [dispatch], so delays
 * survive the time before, between and after windows.
 */
internal class Win32MainCoroutineDispatcher(
    private val invokeImmediately: Boolean,
) : MainCoroutineDispatcher() {

    override val immediate: MainCoroutineDispatcher =
        if (invokeImmediately) this else Win32MainCoroutineDispatcher(invokeImmediately = true)

    override fun isDispatchNeeded(context: CoroutineContext): Boolean =
        !invokeImmediately ||
            Win32RuntimeHooks.uiDispatcher == null ||
            Win32RuntimeHooks.isOnUiThread?.invoke() != true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        // Plain runnables (asExecutor) carry no interceptor; tag them so requeueMain recognizes them.
        PreWindowMainQueue.dispatch(if (context[ContinuationInterceptor] == null) context + this else context, block)
    }

    override fun toString(): String =
        if (invokeImmediately) "Win32MainDispatcher.immediate" else "Win32MainDispatcher"
}
