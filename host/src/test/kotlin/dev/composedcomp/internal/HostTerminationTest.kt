package dev.composedcomp.internal

import dev.composedcomp.DirectCompositionCloseReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostTerminationTest {

    private class Window {
        val gate = WindowNativeGate().apply { open() }
        val reported = mutableListOf<Throwable>()
        val delivered = mutableListOf<DirectCompositionCloseReason>()
        var closed = false
        var pumped = 0
        var wakes = 0
        var onReport: (Throwable) -> Unit = {}
        val termination = HostTermination(gate, { reported += it; onReport(it) }) { wakes++ }

        fun end(lost: Boolean = false, cancelInput: () -> Unit = {}) = termination.end(
            lost = lost,
            cancelInput = cancelInput,
            deliver = { delivered += it },
            isClosed = { closed },
            pump = { pumped++ },
        )
    }

    @Test
    fun `a failure is delivered even when the exception handler already closed the window`() {
        val w = Window()
        w.onReport = { w.closed = true } // an app's handler that closes on any error
        val failure = IllegalStateException("device lost")
        w.termination.fail(failure)
        assertEquals(DirectCompositionCloseReason.Failure(failure), w.end())
        assertEquals(listOf<DirectCompositionCloseReason>(DirectCompositionCloseReason.Failure(failure)), w.delivered)
        assertEquals(0, w.pumped, "the app closed: no pump")
    }

    @Test
    fun `input cancellation throwing doesn't skip the delivery or the pump`() {
        val w = Window()
        val cancelError = RuntimeException("pointer callback")
        assertEquals(DirectCompositionCloseReason.WindowLost, w.end(lost = true) { throw cancelError })
        assertEquals(listOf<DirectCompositionCloseReason>(DirectCompositionCloseReason.WindowLost), w.delivered)
        assertEquals(listOf<Throwable>(cancelError), w.reported)
        assertEquals(1, w.pumped)
    }

    @Test
    fun `the first failure wins, each failure is reported once, and native work stops at once`() {
        val w = Window()
        val first = IllegalStateException("SetWindowPos")
        val second = IllegalStateException("commit")
        // Failing from inside native work (the gate held) doesn't block, and the next native work is skipped.
        w.gate.ifLive(Unit) { w.termination.fail(first) }
        assertFalse(w.gate.isLive)
        assertEquals(null, w.gate.ifLive(null) { "ran" })
        w.termination.fail(first)
        w.termination.fail(second)
        assertEquals(listOf<Throwable>(first, second), w.reported)
        assertTrue(w.wakes >= 1, "the loop is woken out of its native wait")
        assertEquals(DirectCompositionCloseReason.Failure(first), w.end(lost = true))
        assertEquals(1, w.delivered.size)
    }

    @Test
    fun `a window that neither failed nor was lost ends with nothing delivered`() {
        val w = Window()
        assertNull(w.end())
        assertTrue(w.delivered.isEmpty())
        assertTrue(w.gate.isLive, "a normal close's teardown closes the gate itself")
    }
}
