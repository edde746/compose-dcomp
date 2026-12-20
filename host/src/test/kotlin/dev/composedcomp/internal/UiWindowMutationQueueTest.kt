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

    @Test
    fun `nested show then hide and close in first onFramePresented never re-shows or activates`() {
        // Reproduces exact blocker 1: start hidden -> onReady shows inline -> Frame 0 renders ->
        // onFramePresented hides (and optionally closes) -> renderComposeFrame finally flushes ->
        // non-reentrant drain must NOT execute hide inside show, and show must recheck close and
        // latest visibility before calling showWindow(true) or bringToFront().
        fun runScenario(closeInCallback: Boolean) {
            var inRenderFrame = false
            var closed = false
            var requestedVisible = false
            var hideSeq = 0L
            var nativeShown = false
            val ops = mutableListOf<String>()

            lateinit var queue: UiWindowMutationQueue
            queue = UiWindowMutationQueue(
                isOnUiThread = { true },
                dispatchToUiThread = { error("UI-thread test must not post off-thread") },
                isUnsafeNow = { inRenderFrame },
                isClosed = { closed },
                onException = { throw it },
            )

            fun canShow(expectedHideSeq: Long): Boolean = !closed && requestedVisible && hideSeq == expectedHideSeq

            fun requestVisible(want: Boolean) {
                val hideGen = if (want) {
                    requestedVisible = true
                    hideSeq
                } else {
                    requestedVisible = false
                    ++hideSeq
                }
                queue.submit(deferIfUnsafe = true) {
                    if (closed) return@submit
                    if (!want) {
                        nativeShown = false
                        ops.add("showWindow(false)")
                        return@submit
                    }
                    if (!canShow(hideGen) || nativeShown) return@submit
                    // Render Frame 0 while hidden
                    inRenderFrame = true
                    try {
                        ops.add("renderFrame0")
                        // First onFramePresented callback fires synchronously at end of Frame 0
                        requestVisible(false)
                        if (closeInCallback) {
                            closed = true
                            queue.clear()
                            ops.add("closeRequested")
                        }
                    } finally {
                        inRenderFrame = false
                        // Mirror DirectCompositionWindow.flushSafeDeferredWork loop: must break
                        // cleanly when flushIfSafe() returns false during an active outer drain.
                        while (queue.flushIfSafe()) {}
                    }
                    if (!canShow(hideGen)) {
                        ops.add("showAbortedAfterFrame0")
                        return@submit
                    }
                    nativeShown = true
                    ops.add("showWindow(true)")
                }
            }

            // Start hidden, then onReady sets isVisible = true inline on UI thread
            requestVisible(true)

            assertFalse(nativeShown, "Window must never become visible (closeInCallback=$closeInCallback)")
            assertFalse(ops.contains("showWindow(true)"), "showWindow(true) must never be called: $ops")
            if (closeInCallback) {
                assertEquals(listOf("renderFrame0", "closeRequested", "showAbortedAfterFrame0"), ops)
            } else {
                assertEquals(listOf("renderFrame0", "showAbortedAfterFrame0", "showWindow(false)"), ops)
            }
        }

        runScenario(closeInCallback = false)
        runScenario(closeInCallback = true)
    }

    @Test
    fun `off-thread submissions preserve cross-thread FIFO order ahead of later UI submissions`() {
        var onUi = false
        val uiInbox = ArrayDeque<() -> Unit>()
        val executed = mutableListOf<String>()

        val queue = UiWindowMutationQueue(
            isOnUiThread = { onUi },
            dispatchToUiThread = { uiInbox.addLast(it) },
            isUnsafeNow = { false },
            isClosed = { false },
            onException = { throw it },
        )

        // Background thread submits A and B (coalesces into one posted drain)
        queue.submit(deferIfUnsafe = true) { executed.add("A:bg1") }
        queue.submit(deferIfUnsafe = true) { executed.add("B:bg2") }
        assertEquals(1, uiInbox.size)

        // UI thread submits C BEFORE the posted drain runs -> A and B were already appended under lock,
        // so draining immediately executes A -> B -> C in strict submission order!
        onUi = true
        queue.submit(deferIfUnsafe = false) { executed.add("C:ui3") }
        assertEquals(listOf("A:bg1", "B:bg2", "C:ui3"), executed)

        // Running the posted drain afterward is a clean no-op
        while (uiInbox.isNotEmpty()) uiInbox.removeFirst().invoke()
        assertEquals(listOf("A:bg1", "B:bg2", "C:ui3"), executed)
    }
}
