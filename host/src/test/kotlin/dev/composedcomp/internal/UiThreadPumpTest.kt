package dev.composedcomp.internal

import kotlinx.coroutines.Runnable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiThreadPumpTest {

    /**
     * A lost window's UI thread, as the host runs it: [pumpUiThreadUntil] on its own thread, the dispatcher's wake
     * unparking it (the native wake is gone), until [close]. [wakes] counts the dispatcher's wakes.
     */
    private class LostWindowThread : AutoCloseable {
        private val closed = AtomicBoolean(false)
        val wakes = AtomicInteger(0)
        val dispatcher: Win32UiDispatcher
        val thread: Thread
        val finished = CompletableFuture<Boolean>() // the thread's interrupt flag once the pump returned

        init {
            val ready = CompletableFuture<Win32UiDispatcher>()
            thread = Thread {
                val self = Thread.currentThread()
                val disp = Win32UiDispatcher(self.threadId()) {
                    wakes.incrementAndGet()
                    LockSupport.unpark(self)
                }
                ready.complete(disp)
                pumpUiThreadUntil(disp, Win32OutOfFrameExecutor(disp) { throw it }, isDone = { closed.get() }, onException = { throw it })
                finished.complete(Thread.currentThread().isInterrupted)
            }
            thread.isDaemon = true
            thread.start()
            dispatcher = ready.get(5, TimeUnit.SECONDS)
        }

        fun post(block: () -> Unit) = dispatcher.dispatch(EmptyCoroutineContext, Runnable { block() })

        /** As `DirectCompositionWindowState.close`: from any thread, then the UI thread is woken. */
        override fun close() {
            closed.set(true)
            LockSupport.unpark(thread)
        }

        /** Waits until the pump thread is in [state] (it gets there within [ms] or the test fails). */
        fun awaitState(state: Thread.State, ms: Long = 2000) {
            val deadline = System.nanoTime() + ms * 1_000_000
            while (thread.state != state) {
                check(System.nanoTime() < deadline) { "pump thread is ${thread.state}, expected $state" }
                Thread.sleep(1)
            }
        }
    }

    @Test
    fun `idle, the UI thread waits without a timeout and a post from another thread wakes it`() {
        LostWindowThread().use { ui ->
            // Parked with no deadline: WAITING, not TIMED_WAITING (a fixed poll would show as TIMED_WAITING).
            ui.awaitState(Thread.State.WAITING)
            val ranOn = CompletableFuture<Thread>()
            ui.post { ranOn.complete(Thread.currentThread()) }
            assertEquals(ui.thread, ranOn.get(1, TimeUnit.SECONDS), "the post ran on the UI thread")
            ui.awaitState(Thread.State.WAITING)
            assertTrue(!ui.finished.isDone, "the UI thread runs until the app closes")
        }
    }

    @Test
    fun `a delayed task wakes the UI thread when it's due, with no wake in between`() {
        LostWindowThread().use { ui ->
            ui.awaitState(Thread.State.WAITING)
            val ranAt = CompletableFuture<Long>()
            val start = System.nanoTime()
            ui.post {
                ui.dispatcher.invokeOnTimeout(300, Runnable { ranAt.complete(System.nanoTime()) }, EmptyCoroutineContext)
            }
            ui.awaitState(Thread.State.TIMED_WAITING) // until the task's due time
            val wakesBefore = ui.wakes.get()
            val elapsedMs = (ranAt.get(2, TimeUnit.SECONDS) - start) / 1_000_000
            assertTrue(elapsedMs in 290..1000, "ran when due, after $elapsedMs ms")
            assertEquals(wakesBefore, ui.wakes.get(), "the due time woke it, not a wake")
            ui.awaitState(Thread.State.WAITING)
        }
    }

    @Test
    fun `a task that uses up the thread's unpark permit doesn't leave the next post unable to wake it`() {
        LostWindowThread().use { ui ->
            ui.awaitState(Thread.State.WAITING)
            val inTask = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            ui.post {
                inTask.countDown()
                release.await() // parks: the wake below unparks this wait, not the pump's
            }
            inTask.await(1, TimeUnit.SECONDS)
            ui.awaitState(Thread.State.WAITING)
            // Sets the wake flag (and unparks the task's wait); cancelled before the pump looks at it again.
            val timer = ui.dispatcher.invokeOnTimeout(60_000, Runnable {}, EmptyCoroutineContext)
            timer.dispose()
            release.countDown()
            ui.awaitState(Thread.State.WAITING) // the pump, idle again
            val ran = CompletableFuture<Unit>()
            ui.post { ran.complete(Unit) }
            ran.get(1, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `an interrupt doesn't make the UI thread spin and is kept for it`() {
        val ui = LostWindowThread()
        ui.awaitState(Thread.State.WAITING)
        ui.thread.interrupt()
        // A park returns at once while interrupted: a pump that didn't clear it would stay RUNNABLE.
        ui.awaitState(Thread.State.WAITING)
        Thread.sleep(50)
        assertEquals(Thread.State.WAITING, ui.thread.state)
        val ran = CompletableFuture<Unit>()
        ui.post { ran.complete(Unit) }
        ran.get(1, TimeUnit.SECONDS)
        ui.close()
        assertTrue(ui.finished.get(5, TimeUnit.SECONDS), "the interrupt is restored when the pump returns")
    }

    @Test
    fun `closing the window from another thread ends the pump`() {
        val ui = LostWindowThread()
        ui.awaitState(Thread.State.WAITING)
        Thread { ui.close() }.start()
        ui.finished.get(5, TimeUnit.SECONDS)
    }
}
