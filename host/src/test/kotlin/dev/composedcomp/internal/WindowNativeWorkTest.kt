package dev.composedcomp.internal

import dev.composedcomp.SyntheticUnderlayNative
import dev.composedcomp.SyntheticUnderlaySurface
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowNativeWorkTest {

    private class FakeUnderlay : SyntheticUnderlayNative {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val resizedOn = CompletableFuture<Thread>()
        val inFrame = CountDownLatch(1)
        val releaseFrame = CountDownLatch(1)
        var blockFrame = false
        override fun swapChain() = 1L
        override fun presentCount() = 7L
        override fun resize(widthPx: Int, heightPx: Int): Int {
            events += "resize"
            resizedOn.complete(Thread.currentThread())
            return DcompAbi.OK
        }
        override fun renderFrame(phaseSeconds: Float): Int {
            events += "frame"
            if (blockFrame) {
                inFrame.countDown()
                releaseFrame.await(5, TimeUnit.SECONDS)
                events += "frame done"
            }
            return DcompAbi.OK
        }
        override fun destroy() {
            events += "destroy"
        }
    }

    private fun windowWith(ui: TestUiThread, native: FakeUnderlay): Pair<WindowNativeWork, SyntheticUnderlaySurface> {
        val work = WindowNativeWork()
        work.dispatcher = ui.dispatcher
        work.start()
        val synth = SyntheticUnderlaySurface(native, ui.dispatcher)
        work.synths += synth
        return work to synth
    }

    @Test
    fun `stopping the window's work waits for the producer's frame in flight, then its calls are skipped`() {
        TestUiThread().use { ui ->
            val native = FakeUnderlay().apply { blockFrame = true }
            val (work, synth) = windowWith(ui, native)
            val producer = Thread { synth.renderFrame(0f) }
            producer.start()
            val stopping = CountDownLatch(1)
            val stopped = CompletableFuture<Unit>()
            try {
                assertTrue(native.inFrame.await(5, TimeUnit.SECONDS))
                // The window ends (any way): its work stops, then its planes are deleted.
                ui.post {
                    stopping.countDown()
                    work.stop()
                    native.events += "planes deleted"
                    stopped.complete(Unit)
                }
                assertTrue(stopping.await(5, TimeUnit.SECONDS))
            } finally {
                native.releaseFrame.countDown()
            }
            stopped.get(5, TimeUnit.SECONDS)
            producer.join(5000)
            assertEquals(listOf("frame", "frame done", "planes deleted"), native.events.toList())
            assertFalse(work.isLive)
            assertFalse(synth.renderFrame(1f), "no frame once stopped")
            synth.resize(10, 10)
            assertEquals(7L, synth.presentCount)
            assertEquals(listOf("frame", "frame done", "planes deleted"), native.events.toList())
        }
    }

    @Test
    fun `a producer's resize runs on the UI thread, ordered with plane deletion`() {
        TestUiThread().use { ui ->
            val native = FakeUnderlay()
            val (_, synth) = windowWith(ui, native)
            val producer = Thread { synth.resize(640, 360) }
            producer.start()
            assertEquals(ui.thread, native.resizedOn.get(5, TimeUnit.SECONDS))
            producer.join(5000)
        }
    }

    @Test
    fun `a surface closed by its producer is destroyed on the UI thread`() {
        TestUiThread().use { ui ->
            val native = FakeUnderlay()
            val destroyedOn = CompletableFuture<Thread>()
            val synth = SyntheticUnderlaySurface(native, ui.dispatcher) { destroyedOn.complete(Thread.currentThread()) }
            Thread { synth.close() }.start()
            assertEquals(ui.thread, destroyedOn.get(5, TimeUnit.SECONDS))
        }
    }
}
