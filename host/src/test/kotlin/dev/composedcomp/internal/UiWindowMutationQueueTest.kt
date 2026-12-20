package dev.composedcomp.internal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UiWindowMutationQueueTest {

    @Test
    fun `press followed by release in one dispatch batch still starts move with press serial`() {
        // Simulates a Wayland wl_display_dispatch_pending() batch carrying both pointer press
        // (serial=42) and pointer release (serial=43) before returning to the main event loop.
        var sceneDispatchDepth = 0
        var activeGestureSerial = 0
        var moveStartedWithSerial = 0
        val log = mutableListOf<String>()

        lateinit var queue: UiWindowMutationQueue
        queue = UiWindowMutationQueue(
            isOnUiThread = { true },
            dispatchToUiThread = { error("UI-thread mutation must not fall back to general dispatcher") },
            isUnsafeNow = { sceneDispatchDepth > 0 },
            isClosed = { false },
            onException = { throw it },
        )

        fun dispatchNativeEvent(event: () -> Unit) {
            sceneDispatchDepth++
            try {
                event()
            } finally {
                sceneDispatchDepth--
                if (sceneDispatchDepth == 0) {
                    queue.flushIfSafe()
                }
            }
        }

        // Single native dispatch batch: Press(serial=42) then Release(serial=43)
        activeGestureSerial = 42
        dispatchNativeEvent {
            log.add("press_scene_dispatch")
            // Compose pointer handler requests startWindowMove() while sceneDispatchDepth == 1
            queue.submit(deferIfUnsafe = true) {
                log.add("cancel_pointer_input")
                moveStartedWithSerial = activeGestureSerial
                activeGestureSerial = 0
                log.add("begin_move:$moveStartedWithSerial")
            }
            // Must not run synchronously inside sendPointerEvent
            assertEquals(0, moveStartedWithSerial)
        }
        // Release arrives next in the SAME native dispatch batch and clears activeGestureSerial
        activeGestureSerial = 0
        dispatchNativeEvent {
            log.add("release_scene_dispatch")
        }

        assertEquals(42, moveStartedWithSerial)
        assertEquals(
            listOf("press_scene_dispatch", "cancel_pointer_input", "begin_move:42", "release_scene_dispatch"),
            log,
        )
    }

    @Test
    fun `FIFO order is preserved across deferred and inline mutations and outermost safe exit`() {
        var sceneDispatchDepth = 0
        var inRenderFrame = false
        val executed = mutableListOf<String>()
        val dispatchedToUi = ArrayDeque<() -> Unit>()

        val queue = UiWindowMutationQueue(
            isOnUiThread = { true },
            dispatchToUiThread = { dispatchedToUi.addLast(it) },
            isUnsafeNow = { sceneDispatchDepth > 0 || inRenderFrame },
            isClosed = { false },
            onException = { throw it },
        )

        // Nested unsafe dispatch (e.g. sendKeyEvent inside handleNativeEvent):
        // deferred mutation A, then non-deferred inline setter B -> B must NOT overtake A!
        sceneDispatchDepth++
        queue.submit(deferIfUnsafe = true) { executed.add("A:placementFullscreen") }
        queue.submit(deferIfUnsafe = false) { executed.add("B:title") }

        sceneDispatchDepth++
        queue.submit(deferIfUnsafe = true) { executed.add("C:bounds") }
        sceneDispatchDepth--
        // Still inside outer dispatch (depth == 1): nothing flushes yet
        queue.flushIfSafe()
        assertTrue(executed.isEmpty())

        // Outermost exit flushes A -> B -> C in exact submission order BEFORE returning to caller
        sceneDispatchDepth--
        queue.flushIfSafe()
        assertEquals(listOf("A:placementFullscreen", "B:title", "C:bounds"), executed)

        // Subsequent inline mutation D runs after A, B, C
        queue.submit(deferIfUnsafe = true) { executed.add("D:placementNormal") }
        assertEquals(listOf("A:placementFullscreen", "B:title", "C:bounds", "D:placementNormal"), executed)

        // Mid-frame drain does not run deferred mutations; outermost frame exit flushes them
        inRenderFrame = true
        queue.submit(deferIfUnsafe = true) { executed.add("E:midFramePlacement") }
        queue.flushIfSafe()
        assertEquals(4, executed.size)
        inRenderFrame = false
        queue.flushIfSafe()
        assertEquals(listOf("A:placementFullscreen", "B:title", "C:bounds", "D:placementNormal", "E:midFramePlacement"), executed)
        assertTrue(dispatchedToUi.isEmpty())
    }

    @Test
    fun `pending work is dropped once close is requested and off-thread work respects close and safety`() {
        var onUi = false
        var inRenderFrame = false
        var closed = false
        val uiInbox = ArrayDeque<() -> Unit>()
        val executed = mutableListOf<String>()

        lateinit var queue: UiWindowMutationQueue
        queue = UiWindowMutationQueue(
            isOnUiThread = { onUi },
            dispatchToUiThread = { uiInbox.addLast(it) },
            isUnsafeNow = { inRenderFrame },
            isClosed = { closed },
            onException = { throw it },
        )

        // Off-thread mutation queued into uiInbox, then drained inside renderComposeFrame (unsafe!)
        queue.submit(deferIfUnsafe = true) { executed.add("offThreadDeferred") }
        onUi = true
        inRenderFrame = true
        while (uiInbox.isNotEmpty()) uiInbox.removeFirst().invoke()
        assertTrue(executed.isEmpty())
        assertTrue(queue.hasPending())

        // Close requested while pending -> drops pending work completely
        closed = true
        queue.clear()
        assertFalse(queue.hasPending())
        inRenderFrame = false
        queue.flushIfSafe()
        assertTrue(executed.isEmpty())

        // Also verify mid-flush close drops remaining queued items
        closed = false
        inRenderFrame = true
        queue.submit(deferIfUnsafe = true) {
            executed.add("firstCloses")
            closed = true
            queue.clear()
        }
        queue.submit(deferIfUnsafe = true) {
            executed.add("mustNotRunAfterClose")
        }
        inRenderFrame = false
        queue.flushIfSafe()
        assertEquals(listOf("firstCloses"), executed)
        assertFalse(queue.hasPending())
    }
}
