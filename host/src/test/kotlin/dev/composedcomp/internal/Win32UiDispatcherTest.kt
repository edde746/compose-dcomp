package dev.composedcomp.internal

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Win32UiDispatcherTest {
    private val uiThread = Thread.currentThread()
    private var wakes = 0
    private val dispatcher = Win32UiDispatcher(uiThread.threadId()) { wakes++ }
    private val rethrow: (Throwable) -> Unit = { throw it }

    @Test
    fun `closing the window runs composition effect cleanup on the UI thread`() {
        val recomposer = FrameRecomposer(dispatcher) {}
        val effects = CoroutineScope(recomposer.compositionContext.effectCoroutineContext)
        var cleanupThread: Thread? = null
        val effect = effects.launch {
            try {
                awaitCancellation()
            } finally {
                cleanupThread = Thread.currentThread()
            }
        }
        while (dispatcher.drainDueTasks(rethrow)) { }

        effect.cancel()
        recomposer.close()
        dispatcher.shutdown(rethrow)

        assertEquals(uiThread, cleanupThread)
        assertTrue(effect.isCompleted)
    }

    @Test
    fun `shutdown cancels delays on the UI thread and survives coroutines that never stop yielding`() {
        var cleanupThread: Thread? = null
        val delayed = CoroutineScope(dispatcher).launch {
            try {
                delay(Long.MAX_VALUE - 1)
            } finally {
                cleanupThread = Thread.currentThread()
            }
        }
        lateinit var spin: Runnable
        spin = Runnable { dispatcher.dispatch(EmptyCoroutineContext, spin) }
        spin.run()
        dispatcher.drainDueTasks(rethrow)

        dispatcher.shutdown(rethrow)

        assertTrue(delayed.isCancelled)
        assertEquals(uiThread, cleanupThread)
    }

    @Test
    fun `work submitted after shutdown is cancelled instead of hanging`() = runBlocking {
        dispatcher.shutdown(rethrow)
        assertFailsWith<CancellationException> {
            withTimeout(3_000L) { withContext(dispatcher) { error("must not run") } }
        }
        Unit
    }

    @Test
    fun `a yield loop runs once per drain`() {
        var ticks = 0
        val scope = CoroutineScope(dispatcher + Job())
        scope.launch {
            while (true) {
                ticks++
                yield()
            }
        }
        dispatcher.drainDueTasks(rethrow)
        assertEquals(1, ticks)
        dispatcher.drainDueTasks(rethrow)
        assertEquals(2, ticks)
    }

    @Test
    fun `a flooded queue is worked off in order over several short passes`() {
        val order = mutableListOf<Int>()
        repeat(200) { i ->
            dispatcher.dispatch(EmptyCoroutineContext, Runnable {
                Thread.sleep(1L)
                order += i
            })
        }
        var timerPass = 0
        var passes = 0
        dispatcher.invokeOnTimeout(0L, Runnable { timerPass = passes }, EmptyCoroutineContext)
        while (order.size < 200) {
            passes++
            val before = order.size
            dispatcher.drainDueTasks(rethrow)
            assertTrue(order.size - before <= 20, "one pass ran ${order.size - before} ms of work")
        }
        assertEquals(List(200) { it }, order)
        assertEquals(1, timerPass, "a due timer must not wait for the backlog")
    }

    /**
     * Compose runs an effect's continuation from its own per-frame flush, and leaves the launch it posted here
     * behind. Those leftovers must be consumed as fast as frames create them.
     */
    @OptIn(InternalCoroutinesApi::class)
    @Test
    fun `queue stays bounded over many frames of yielding effects and a busy main dispatcher`() {
        registerSkikoComposeImplementation()
        var queued = 0
        val counting = object : CoroutineDispatcher(), Delay by dispatcher {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued++
                dispatcher.dispatch(context, Runnable {
                    queued--
                    block.run()
                })
            }
        }
        val recomposer = FrameRecomposer(counting) {}
        val scene = CanvasLayersComposeScene(
            frameRecomposer = recomposer,
            size = IntSize(64, 64),
            platformContext = PlatformContext.Empty(),
        )
        var animated = 0
        scene.setContent {
            var tick by remember { mutableStateOf(0) }
            LaunchedEffect(Unit) {
                while (true) {
                    withFrameNanos { tick++ }
                    animated++
                }
            }
            LaunchedEffect(Unit) {
                while (true) {
                    repeat(20) { yield() }
                    withFrameNanos {}
                }
            }
            Box(Modifier.offset { IntOffset(tick % 8, 0) })
        }
        var mainTicks = 0
        val main = CoroutineScope(counting + Job())
        main.launch {
            while (true) {
                mainTicks++
                yield()
            }
        }

        val canvas = Canvas(ImageBitmap(64, 64))
        val peaks = List(10) {
            var peak = 0
            repeat(1_000) {
                dispatcher.drainDueTasks(rethrow)
                recomposer.performFrame(System.nanoTime())
                peak = maxOf(peak, queued)
                dispatcher.drainDueTasks(rethrow)
                scene.measureAndLayout()
                scene.draw(canvas)
            }
            peak
        }
        scene.close()
        recomposer.close()
        dispatcher.shutdown(rethrow)

        assertTrue(animated > 9_900, "only $animated animation frames ran")
        assertTrue(mainTicks > 9_900, "the main loop ran only $mainTicks times")
        assertTrue(peaks.max() < 100, "queue peaks per 1000 frames: $peaks")
    }

    @Test
    fun `delayed tasks run in deadline order unless disposed`() {
        val order = mutableListOf<String>()
        fun after(ms: Long, name: String) =
            dispatcher.invokeOnTimeout(ms, Runnable { order += name }, EmptyCoroutineContext)
        after(Long.MAX_VALUE, "never")
        after(2L, "second")
        after(1L, "first")
        val disposed = after(1L, "disposed")
        assertTrue(dispatcher.nextTimeoutMillis(maxWaitMs = 250L) <= 1)
        disposed.dispose()

        Thread.sleep(5L)
        assertEquals(0, dispatcher.nextTimeoutMillis(maxWaitMs = 250L))
        dispatcher.drainDueTasks(rethrow)

        assertEquals(listOf("first", "second"), order)
        assertEquals(250, dispatcher.nextTimeoutMillis(maxWaitMs = 250L))
    }

    @Test
    fun `only off-thread submissions wake the loop`() {
        dispatcher.dispatch(EmptyCoroutineContext, Runnable {})
        assertEquals(0, wakes)
        thread { dispatcher.dispatch(EmptyCoroutineContext, Runnable {}) }.join()
        assertEquals(1, wakes)
    }
}
