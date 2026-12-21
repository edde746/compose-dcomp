package dev.composedcomp.internal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiThreadPumpTest {

    /**
     * A lost window's UI thread, as the host runs it: [pumpUiThreadUntil] on its own thread, the dispatcher's wake
     * unparking it (the native wake is gone), until [close].
     */
    private class LostWindowThread : AutoCloseable {
        private val closed = AtomicBoolean(false)
        val dispatcher: Win32UiDispatcher
        private val thread: Thread
        val finished = CompletableFuture<Unit>()

        init {
            val ready = CompletableFuture<Win32UiDispatcher>()
            thread = Thread {
                val self = Thread.currentThread()
                val disp = Win32UiDispatcher(self.threadId()) { LockSupport.unpark(self) }
                ready.complete(disp)
                pumpUiThreadUntil(disp, Win32OutOfFrameExecutor(disp) { throw it }, isDone = { closed.get() }, onException = { throw it })
                finished.complete(Unit)
            }
            thread.start()
            dispatcher = ready.get(5, TimeUnit.SECONDS)
        }

        /** As `DirectCompositionWindowState.close`: from any thread, then the UI thread is woken. */
        override fun close() {
            closed.set(true)
            LockSupport.unpark(thread)
        }
    }

    @Test
    fun `the UI thread keeps running Main work after the window is lost, until the app closes`() = runBlocking {
        LostWindowThread().use { ui ->
            // A shutdown off the UI thread that needs it, as an app's playback reports and engine releases do.
            val ranOn = withContext(Dispatchers.Default) {
                withContext(ui.dispatcher) {
                    delay(30) // timed work on the UI thread wakes it too
                    Thread.currentThread()
                }
            }
            assertTrue(ranOn.name.startsWith("Thread-"), "the work ran on the UI thread, got ${ranOn.name}")
            val more = CoroutineScope(ui.dispatcher).launch { delay(10) }
            more.join()
            assertEquals(false, ui.finished.isDone, "the UI thread runs until the app closes")
        }
    }

    @Test
    fun `closing the window from another thread ends the pump`() {
        val ui = LostWindowThread()
        Thread { ui.close() }.start()
        ui.finished.get(5, TimeUnit.SECONDS)
    }
}
