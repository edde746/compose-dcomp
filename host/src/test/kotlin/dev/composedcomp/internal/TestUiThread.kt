package dev.composedcomp.internal

import kotlinx.coroutines.Runnable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.fail

/**
 * A window's UI thread with no native window, as the host runs it once the window is lost: [pumpUiThreadUntil] on its
 * own thread, the dispatcher's wake unparking it, until [close]. Every wait is a bounded handshake: [nextPark] is each
 * park the pump makes (the time it asked for, -1 for none), [wakes] a permit per dispatcher wake.
 */
internal class TestUiThread : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val parks = LinkedBlockingQueue<Long>()
    val wakes = Semaphore(0)
    val dispatcher: Win32UiDispatcher
    val thread: Thread
    /** The thread's interrupt flag once the pump returned. */
    val finished = CompletableFuture<Boolean>()

    init {
        val ready = CompletableFuture<Win32UiDispatcher>()
        thread = Thread {
            val self = Thread.currentThread()
            val disp = Win32UiDispatcher(self.threadId()) {
                wakes.release()
                LockSupport.unpark(self)
            }
            ready.complete(disp)
            pumpUiThreadUntil(
                disp,
                Win32OutOfFrameExecutor(disp) { throw it },
                isDone = { closed.get() },
                onException = { throw it },
                park = { waitNanos ->
                    parks.add(waitNanos)
                    if (waitNanos < 0L) LockSupport.park(disp) else LockSupport.parkNanos(disp, waitNanos)
                },
            )
            // The window's teardown.
            disp.shutdown { throw it }
            finished.complete(Thread.currentThread().isInterrupted)
        }
        thread.isDaemon = true
        thread.start()
        dispatcher = ready.get(5, TimeUnit.SECONDS)
    }

    /** The pump's next park: how long it waits (-1: until woken). */
    fun nextPark(): Long = parks.poll(5, TimeUnit.SECONDS) ?: fail("the UI thread didn't park")

    /** Parks the pump made and the test hasn't taken. */
    fun parksSoFar(): Int = parks.size

    fun post(block: () -> Unit) = dispatcher.dispatch(EmptyCoroutineContext, Runnable { block() })

    /** Runs [block] on the UI thread and returns its result. */
    fun <T> onUi(block: () -> T): T {
        val result = CompletableFuture<T>()
        post {
            try {
                result.complete(block())
            } catch (t: Throwable) {
                result.completeExceptionally(t)
            }
        }
        return result.get(5, TimeUnit.SECONDS)
    }

    /** As `DirectCompositionWindowState.close`: from any thread, then the UI thread is woken. */
    override fun close() {
        closed.set(true)
        LockSupport.unpark(thread)
    }
}
