package dev.composedcomp.internal

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** [Win32UiDispatcher.callOnUiThread]: how other threads reach the window's native work (clipboard, placement…). */
class UiThreadCallTest {

    private class UiThread : AutoCloseable {
        private val closed = AtomicBoolean(false)
        val dispatcher: Win32UiDispatcher
        val thread: Thread

        init {
            val ready = CompletableFuture<Win32UiDispatcher>()
            thread = Thread {
                val self = Thread.currentThread()
                val disp = Win32UiDispatcher(self.threadId()) { LockSupport.unpark(self) }
                ready.complete(disp)
                pumpUiThreadUntil(disp, Win32OutOfFrameExecutor(disp) { throw it }, isDone = { closed.get() }, onException = { throw it })
                // The window's teardown: pending and later calls are answered with their fallback.
                disp.shutdown()
            }
            thread.isDaemon = true
            thread.start()
            dispatcher = ready.get(5, TimeUnit.SECONDS)
        }

        override fun close() {
            closed.set(true)
            LockSupport.unpark(thread)
        }
    }

    @Test
    fun `a call from another thread runs on the UI thread and returns its result or throws its error`() {
        UiThread().use { ui ->
            assertEquals(ui.thread, ui.dispatcher.callOnUiThread(null) { Thread.currentThread() })
            val error = assertFailsWith<IllegalStateException> { ui.dispatcher.callOnUiThread(Unit) { error("native failed") } }
            assertEquals("native failed", error.message)
        }
    }

    @Test
    fun `a worker waiting on the UI thread while the window ends gets the fallback, not a deadlock`() {
        val ui = UiThread()
        val busy = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The UI thread is busy (say, ending the window) when a worker's clipboard call arrives.
        ui.dispatcher.dispatch(kotlin.coroutines.EmptyCoroutineContext, kotlinx.coroutines.Runnable {
            busy.countDown()
            release.await()
            ui.close()
        })
        busy.await(1, TimeUnit.SECONDS)
        val result = CompletableFuture<String?>()
        val worker = Thread { result.complete(ui.dispatcher.callOnUiThread("closed") { "ran" }) }
        worker.start()
        while (worker.state != Thread.State.WAITING) Thread.sleep(1)
        release.countDown() // the UI thread ends without running the call
        assertEquals("closed", result.get(5, TimeUnit.SECONDS))
        ui.thread.join(5000)
        assertEquals("closed", ui.dispatcher.callOnUiThread("closed") { "ran" }, "after the window ended, at once")
    }
}
