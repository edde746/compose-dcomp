package dev.composedcomp.internal

import kotlinx.coroutines.Runnable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiThreadPumpTest {

    @Test
    fun `idle, the UI thread waits without a timeout and a post from another thread wakes it`() {
        TestUiThread().use { ui ->
            assertEquals(-1L, ui.nextPark(), "idle: no deadline")
            val ranOn = CompletableFuture<Thread>()
            ui.post { ranOn.complete(Thread.currentThread()) }
            assertEquals(ui.thread, ranOn.get(5, TimeUnit.SECONDS), "the post ran on the UI thread")
            assertEquals(-1L, ui.nextPark())
            assertTrue(!ui.finished.isDone, "the UI thread runs until the app closes")
        }
    }

    @Test
    fun `a delayed task wakes the UI thread when it's due, with no wake in between`() {
        TestUiThread().use { ui ->
            assertEquals(-1L, ui.nextPark())
            val ranAt = CompletableFuture<Long>()
            val start = System.nanoTime()
            ui.post {
                ui.dispatcher.invokeOnTimeout(300, Runnable { ranAt.complete(System.nanoTime()) }, EmptyCoroutineContext)
            }
            val wait = ui.nextPark()
            assertTrue(wait in 1..300_000_000L, "parks until the task's due time, asked $wait ns")
            ui.wakes.drainPermits()
            val elapsedMs = (ranAt.get(5, TimeUnit.SECONDS) - start) / 1_000_000
            assertTrue(elapsedMs >= 290, "ran when due, after $elapsedMs ms")
            assertEquals(0, ui.wakes.availablePermits(), "the due time woke it, not a wake")
            // A timed park may return a little early (Windows timer granularity): it parks again for the rest.
            var next = ui.nextPark()
            var parks = 0
            while (next >= 0L) {
                assertTrue(next <= wait && ++parks < 100, "parks for the rest of the wait, asked $next ns")
                next = ui.nextPark()
            }
        }
    }

    @Test
    fun `a task that uses up the thread's unpark permit doesn't leave the next post unable to wake it`() {
        TestUiThread().use { ui ->
            assertEquals(-1L, ui.nextPark())
            val inTask = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                ui.post {
                    inTask.countDown()
                    release.await(5, TimeUnit.SECONDS) // parks: the wake below ends up in this wait, not the pump's
                }
                assertTrue(inTask.await(5, TimeUnit.SECONDS))
                // Sets the wake flag (and unparks the task's wait); cancelled before the pump looks at it again.
                ui.dispatcher.invokeOnTimeout(60_000, Runnable {}, EmptyCoroutineContext).dispose()
            } finally {
                release.countDown()
            }
            assertEquals(-1L, ui.nextPark(), "the pump, idle again")
            val ran = CompletableFuture<Unit>()
            ui.post { ran.complete(Unit) }
            ran.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `an interrupt doesn't make the UI thread spin and is kept for it`() {
        val ui = TestUiThread()
        assertEquals(-1L, ui.nextPark())
        ui.thread.interrupt()
        // A park returns at once while interrupted: a pump that didn't clear it would park again and again.
        assertEquals(-1L, ui.nextPark())
        val ran = CompletableFuture<Unit>()
        ui.post { ran.complete(Unit) }
        ran.get(5, TimeUnit.SECONDS)
        assertEquals(-1L, ui.nextPark())
        assertEquals(0, ui.parksSoFar(), "one park per wake")
        ui.close()
        assertTrue(ui.finished.get(5, TimeUnit.SECONDS), "the interrupt is restored when the pump returns")
    }

    @Test
    fun `closing the window from another thread ends the pump`() {
        val ui = TestUiThread()
        assertEquals(-1L, ui.nextPark())
        Thread { ui.close() }.start()
        ui.finished.get(5, TimeUnit.SECONDS)
    }
}
