package dev.composedcomp.internal

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [Win32UiDispatcher.callOnUiThread]: how other threads reach the window's native work (clipboard, placement…). */
class UiThreadCallTest {

    @Test
    fun `a call from another thread runs on the UI thread and returns its result or throws its error`() {
        TestUiThread().use { ui ->
            assertEquals(ui.thread, ui.dispatcher.callOnUiThread(null) { Thread.currentThread() })
            val error = assertFailsWith<IllegalStateException> { ui.dispatcher.callOnUiThread(Unit) { error("native failed") } }
            assertEquals("native failed", error.message)
        }
    }

    @Test
    fun `a worker queued on the UI thread can be joined from the window's disposal`() {
        TestUiThread().use { ui ->
            assertEquals(-1L, ui.nextPark())
            val ran = CompletableFuture<Boolean>()
            val result = CompletableFuture<String>()
            val joined = ui.onUi {
                // Disposal of a window whose worker calls into it (clipboard, a plane's visual) meanwhile.
                ui.wakes.drainPermits()
                val worker = Thread { result.complete(ui.dispatcher.callOnUiThread("closed") { ran.complete(true); "ran" }) }
                worker.start()
                assertTrue(ui.wakes.tryAcquire(5, TimeUnit.SECONDS), "the worker's call is queued")
                ui.dispatcher.stopCalls() // the window's native work stops before the app's disposal
                worker.join(5000)
                !worker.isAlive
            }
            assertTrue(joined, "the worker got its answer without the UI thread running the call")
            assertEquals("closed", result.get(5, TimeUnit.SECONDS))
            assertEquals(-1L, ui.nextPark())
            assertFalse(ran.isDone, "the queued call doesn't run once the window's work stopped")
        }
    }

    @Test
    fun `once the window's work stopped, a call is answered at once`() {
        TestUiThread().use { ui ->
            ui.onUi { ui.dispatcher.stopCalls() }
            assertEquals("closed", ui.dispatcher.callOnUiThread("closed") { "ran" })
        }
    }
}
