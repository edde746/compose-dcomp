package dev.composedcomp.shims

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.internal.MainDispatcherFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/**
 * High-priority zero-AWT [MainDispatcherFactory] registered via `META-INF/services`.
 *
 * Outranks `kotlinx-coroutines-swing`'s `SwingDispatcherFactory` (priority 0) so `Dispatchers.Main`
 * and Compose's `FontListFontFamilyTypefaceAdapter` always dispatch onto the native UI thread
 * and never initialize `javax.swing.SwingUtilities` / AWT EDT.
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
internal class Win32MainCoroutineDispatcher(
    private val invokeImmediately: Boolean,
) : MainCoroutineDispatcher(), Delay {

    private companion object {
        // Lazily initialized only if Dispatchers.Main is used outside an active
        // DirectCompositionWindow host (e.g. headless unit tests or pre-window startup).
        val fallbackExecutor: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "compose-dcomp-main-fallback").apply { isDaemon = true }
            }
        }
        val fallbackDispatcher: ExecutorCoroutineDispatcher by lazy {
            fallbackExecutor.asCoroutineDispatcher()
        }
    }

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
        val target = Win32RuntimeHooks.uiDispatcher ?: fallbackDispatcher
        target.dispatch(context, block)
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val uiDelay = Win32RuntimeHooks.uiDispatcher as? Delay
        if (uiDelay != null) {
            uiDelay.scheduleResumeAfterDelay(timeMillis, continuation)
            return
        }
        val future = fallbackExecutor.schedule(
            { with(continuation) { resumeUndispatched(Unit) } },
            timeMillis.coerceAtLeast(0L),
            TimeUnit.MILLISECONDS,
        )
        continuation.invokeOnCancellation { future.cancel(false) }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val uiDelay = Win32RuntimeHooks.uiDispatcher as? Delay
        if (uiDelay != null) {
            return uiDelay.invokeOnTimeout(timeMillis, block, context)
        }
        val future = fallbackExecutor.schedule(block, timeMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return DisposableHandle { future.cancel(false) }
    }

    override fun toString(): String =
        if (invokeImmediately) "Win32MainDispatcher.immediate" else "Win32MainDispatcher"
}
