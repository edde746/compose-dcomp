package dev.composedcomp.internal

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.FrameRecomposer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The window's UI thread sends the global snapshot's apply notifications between frames, as the window's
 * `FrameRecomposer` registers Compose's `GlobalSnapshotManager` on it through [Win32UiDispatcher]: a `snapshotFlow`
 * sees a write while the window draws nothing (minimized), and a burst of writes costs the UI thread one wake. No frame
 * runs here at all.
 */
class BetweenFrameApplyTest {

    @Test
    fun `writes are applied on the UI thread without a frame, a burst from another thread with one wake`() {
        TestUiThread().use { ui ->
            assertEquals(-1L, ui.nextPark())
            val recomposer = ui.onUi { FrameRecomposer(ui.dispatcher) {} }
            try {
                awaitIdle(ui)
                val state = mutableIntStateOf(0)
                val applied = LinkedBlockingQueue<Pair<Int, Thread>>()
                val observer = Snapshot.registerApplyObserver { changed, _ ->
                    if (state in changed) applied.add(state.intValue to Thread.currentThread())
                }
                try {
                    // From another thread while the UI thread is busy in a task: the burst asks for one wake.
                    val busy = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    ui.post {
                        busy.countDown()
                        release.await(5, TimeUnit.SECONDS)
                    }
                    assertTrue(busy.await(5, TimeUnit.SECONDS))
                    ui.wakes.drainPermits()
                    repeat(100) { state.intValue = it + 1 }
                    assertEquals(1, ui.wakes.availablePermits(), "one wake for 100 writes")
                    release.countDown()
                    val (value, thread) = applied.poll(5, TimeUnit.SECONDS) ?: fail("the writes were never applied")
                    assertEquals(100, value)
                    assertEquals(ui.thread, thread, "applied on the UI thread")
                    awaitIdle(ui)

                    // From a task on the UI thread: applied by the loop's next turn, with no wake.
                    ui.wakes.drainPermits()
                    ui.post { state.intValue = 101 }
                    ui.wakes.drainPermits() // the post's own wake
                    val (uiValue, uiThread) = applied.poll(5, TimeUnit.SECONDS) ?: fail("the UI thread's write was never applied")
                    assertEquals(101, uiValue)
                    assertEquals(ui.thread, uiThread)
                    awaitIdle(ui)
                    assertEquals(0, ui.wakes.availablePermits(), "no wake for the UI thread's own write")
                } finally {
                    observer.dispose()
                }
            } finally {
                ui.onUi { recomposer.close() }
            }
        }
    }

    /** Until the pump parks with nothing to do: every task so far ran, the apply pump's coroutine waits for writes. */
    private fun awaitIdle(ui: TestUiThread) {
        repeat(100) { if (ui.nextPark() == -1L && ui.parksSoFar() == 0) return }
        fail("the UI thread never went idle")
    }
}
