package dev.composedcomp.internal

import dev.composedcomp.DirectCompositionWindowState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
        fun runScenario(closeInCallback: Boolean) {
            var inRenderFrame = false
            var closed = false
            var nativeShown = false
            val ops = mutableListOf<String>()
            val state = DirectCompositionWindowState()
            state.updateVisibleFromHost(false)

            lateinit var queue: UiWindowMutationQueue
            lateinit var coordinator: WindowVisibilityCoordinator
            queue = UiWindowMutationQueue(
                isOnUiThread = { true },
                dispatchToUiThread = { error("UI-thread test must not post off-thread") },
                isUnsafeNow = { inRenderFrame },
                isClosed = { closed },
                onException = { throw it },
            )
            coordinator = WindowVisibilityCoordinator(queue = queue, isClosed = { closed })

            fun applyVisible(want: Boolean, expectedGen: Long) {
                if (!coordinator.isCurrent(want, expectedGen)) return
                if (!want) {
                    nativeShown = false
                    state.updateVisibleFromHost(false)
                    ops.add("showWindow(false)")
                    return
                }
                if (nativeShown) {
                    state.updateVisibleFromHost(true)
                    return
                }
                inRenderFrame = true
                try {
                    ops.add("renderFrame0")
                    state.isVisible = false
                    if (closeInCallback) {
                        closed = true
                        queue.clear()
                        ops.add("closeRequested")
                    }
                } finally {
                    inRenderFrame = false
                    while (queue.flushIfSafe()) {}
                }
                if (!coordinator.isCurrent(wantVisible = true, expectedGeneration = expectedGen)) {
                    ops.add("showAbortedAfterFrame0")
                    return
                }
                nativeShown = true
                state.updateVisibleFromHost(true)
                ops.add("showWindow(true)")
            }

            state.onVisibleChanged = { want -> coordinator.requestVisible(want, ::applyVisible) }

            // Start hidden, then onReady sets isVisible = true inline on UI thread
            state.isVisible = true

            assertFalse(nativeShown, "Window must never become visible (closeInCallback=$closeInCallback)")
            assertFalse(state.isVisible, "Window state must remain hidden (closeInCallback=$closeInCallback)")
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
    fun `racing background hide and UI show never leaves hidden window reporting visible`() {
        // Interleaving 1: Start hidden -> background hide acquires lock & bumps sequence before drain ->
        // UI show acquires lock second -> drain ignores superseded hide and applies show ->
        // native and DirectCompositionWindowState both agree (true).
        run {
            var onUi = false
            val uiInbox = ArrayDeque<() -> Unit>()
            var nativeShown = false
            val ops = mutableListOf<String>()
            val state = DirectCompositionWindowState()
            state.updateVisibleFromHost(false)

            val queue = UiWindowMutationQueue(
                isOnUiThread = { onUi },
                dispatchToUiThread = { uiInbox.addLast(it) },
                isUnsafeNow = { false },
                isClosed = { false },
                onException = { throw it },
            )
            val coordinator = WindowVisibilityCoordinator(queue = queue, isClosed = { false })

            fun applyVisible(want: Boolean, expectedGen: Long) {
                if (!coordinator.isCurrent(want, expectedGen)) return
                if (!want) {
                    nativeShown = false
                    state.updateVisibleFromHost(false)
                    ops.add("hide:$expectedGen")
                } else {
                    nativeShown = true
                    state.updateVisibleFromHost(true)
                    ops.add("show:$expectedGen")
                }
            }
            state.onVisibleChanged = { want -> coordinator.requestVisible(want, ::applyVisible) }

            // Background thread submits hide (bumps generation 0 -> 1, enqueues Hide(1), posts drain)
            onUi = false
            state.isVisible = false
            assertEquals(1, uiInbox.size)

            // UI thread submits show BEFORE posted drain runs (bumps generation 1 -> 2, enqueues Show(2), drains FIFO)
            onUi = true
            state.isVisible = true

            // Run the posted drain afterward (must be a no-op)
            while (uiInbox.isNotEmpty()) uiInbox.removeFirst().invoke()

            assertTrue(nativeShown, "Native window must be visible when UI show won after background hide")
            assertTrue(state.isVisible, "state.isVisible must agree with native window")
            assertEquals(listOf("show:2"), ops, "Superseded hide must be skipped cleanly")
        }

        // Interleaving 2 (review's sequence-bump-before-drain case):
        // Start hidden -> UI show enqueues while deferred/before drain -> background hide bumps sequence
        // and enqueues BEFORE UI drains -> drain ignores superseded show and executes hide ->
        // both native and state.isVisible reconcile to false, and a subsequent isVisible = true is NOT a no-op!
        run {
            var onUi = true
            var unsafeNow = true
            val uiInbox = ArrayDeque<() -> Unit>()
            var nativeShown = false
            val ops = mutableListOf<String>()
            val state = DirectCompositionWindowState()
            state.updateVisibleFromHost(false)

            val queue = UiWindowMutationQueue(
                isOnUiThread = { onUi },
                dispatchToUiThread = { uiInbox.addLast(it) },
                isUnsafeNow = { unsafeNow },
                isClosed = { false },
                onException = { throw it },
            )
            val coordinator = WindowVisibilityCoordinator(queue = queue, isClosed = { false })

            fun applyVisible(want: Boolean, expectedGen: Long) {
                if (!coordinator.isCurrent(want, expectedGen)) return
                if (!want) {
                    nativeShown = false
                    state.updateVisibleFromHost(false)
                    ops.add("hide:$expectedGen")
                } else {
                    nativeShown = true
                    state.updateVisibleFromHost(true)
                    ops.add("show:$expectedGen")
                }
            }
            state.onVisibleChanged = { want -> coordinator.requestVisible(want, ::applyVisible) }

            // UI thread requests show (enqueues Show(1)), cannot drain yet
            onUi = true
            state.isVisible = true
            assertTrue(state.isVisible)
            assertFalse(nativeShown)

            // Background thread requests hide BEFORE UI drains (bumps generation 1 -> 2, enqueues Hide(2))
            onUi = false
            state.isVisible = false

            // UI thread exits unsafe section and drains FIFO
            onUi = true
            unsafeNow = false
            queue.flushIfSafe()
            while (uiInbox.isNotEmpty()) uiInbox.removeFirst().invoke()

            assertFalse(nativeShown, "Superseded show must not show the window")
            assertFalse(state.isVisible, "state.isVisible must be reconciled to false when hide won")
            assertEquals(listOf("hide:2"), ops, "Superseded show must be ignored; winning hide must run")

            // Follow-up show MUST work and never be dropped as a no-op
            state.isVisible = true
            assertTrue(nativeShown, "Follow-up isVisible = true must show the window")
            assertTrue(state.isVisible)
            assertEquals(listOf("hide:2", "show:3"), ops)
        }
    }

    @Test
    fun `concurrent multi-threaded background hide and UI show always reconcile state and native visibility`() {
        val uiThreadId = Thread.currentThread().threadId()

        repeat(200) { round ->
            val uiInbox = ConcurrentLinkedQueue<() -> Unit>()
            val nativeShown = AtomicBoolean(false)
            val state = DirectCompositionWindowState()
            state.updateVisibleFromHost(false)

            val queue = UiWindowMutationQueue(
                isOnUiThread = { Thread.currentThread().threadId() == uiThreadId },
                dispatchToUiThread = { uiInbox.add(it) },
                isUnsafeNow = { false },
                isClosed = { false },
                onException = { throw it },
            )
            val coordinator = WindowVisibilityCoordinator(queue = queue, isClosed = { false })

            fun applyVisible(want: Boolean, expectedGen: Long) {
                if (!coordinator.isCurrent(want, expectedGen)) return
                nativeShown.set(want)
                state.updateVisibleFromHost(want)
            }
            state.onVisibleChanged = { want -> coordinator.requestVisible(want, ::applyVisible) }

            val barrier = CyclicBarrier(2)
            val bgDone = CountDownLatch(1)
            val bgError = AtomicReference<Throwable?>(null)
            val bgThread = Thread({
                try {
                    barrier.await(5, TimeUnit.SECONDS)
                    state.isVisible = false
                } catch (t: Throwable) {
                    bgError.set(t)
                } finally {
                    bgDone.countDown()
                }
            }, "visibility-race-bg-$round")
            bgThread.start()

            barrier.await(5, TimeUnit.SECONDS)
            state.isVisible = true

            assertTrue(bgDone.await(5, TimeUnit.SECONDS), "Background thread timed out in round $round")
            bgError.get()?.let { throw it }

            while (true) {
                val task = uiInbox.poll() ?: break
                task()
            }
            queue.flushIfSafe()

            assertEquals(
                nativeShown.get(),
                state.isVisible,
                "Round $round: state.isVisible (${state.isVisible}) diverged from nativeShown (${nativeShown.get()})",
            )

            // If background hide won, a subsequent show MUST succeed (never stuck as a no-op)
            if (!nativeShown.get()) {
                state.isVisible = true
                assertTrue(nativeShown.get(), "Round $round: follow-up show failed to reveal native window")
                assertTrue(state.isVisible, "Round $round: follow-up show failed to update state.isVisible")
            }
        }
    }

    @Test
    fun `bringToFront preserves show ordering and cancels on intervening hide`() {
        var unsafeNow = true
        var nativeShown = false
        val ops = mutableListOf<String>()

        val queue = UiWindowMutationQueue(
            isOnUiThread = { true },
            dispatchToUiThread = { error("UI-thread test") },
            isUnsafeNow = { unsafeNow },
            isClosed = { false },
            onException = { throw it },
        )
        val coordinator = WindowVisibilityCoordinator(queue = queue, isClosed = { false })

        fun applyVisible(want: Boolean, expectedGen: Long) {
            if (!coordinator.isCurrent(want, expectedGen)) return
            if (!want) {
                nativeShown = false
                ops.add("hide:$expectedGen")
            } else if (!nativeShown) {
                nativeShown = true
                ops.add("show:$expectedGen")
            }
        }

        fun applyBring(token: String?, expectedGen: Long) {
            if (!coordinator.isCurrent(true, expectedGen)) return
            if (!nativeShown) applyVisible(true, expectedGen)
            if (!coordinator.isCurrent(true, expectedGen)) return
            ops.add("front:$token:$expectedGen")
        }

        // Case 1: bringToFront then show -> both succeed in the same visible generation
        coordinator.requestBringToFront("tok-1", ::applyBring)
        coordinator.requestVisible(true, ::applyVisible)
        unsafeNow = false
        queue.flushIfSafe()
        assertEquals(listOf("show:1", "front:tok-1:1"), ops)

        // Case 2: hide -> bringToFront -> hide -> show -> old bringToFront must be superseded
        ops.clear()
        unsafeNow = true
        coordinator.requestVisible(false, ::applyVisible) // gen 2
        coordinator.requestBringToFront("tok-stale", ::applyBring) // gen 3
        coordinator.requestVisible(false, ::applyVisible) // gen 4
        coordinator.requestVisible(true, ::applyVisible) // gen 5
        unsafeNow = false
        queue.flushIfSafe()
        assertTrue(nativeShown)
        assertEquals(emptyList<String>(), ops, "Already visible and earlier hide/bring/hide were superseded")

        // Case 3: actually hide first, then bringToFront -> hide -> show -> only final show runs
        ops.clear()
        coordinator.requestVisible(false, ::applyVisible) // gen 6 -> runs inline, hides
        assertFalse(nativeShown)
        ops.clear()
        unsafeNow = true
        coordinator.requestBringToFront("tok-cancelled", ::applyBring) // gen 7
        coordinator.requestVisible(false, ::applyVisible) // gen 8
        coordinator.requestVisible(true, ::applyVisible) // gen 9
        unsafeNow = false
        queue.flushIfSafe()
        assertTrue(nativeShown)
        assertEquals(listOf("show:9"), ops, "Intervening hide must cancel tok-cancelled activation")
    }

    @Test
    fun `serialized startup failure closes queue skips onReady and propagates to outer teardown`() {
        val boom = IllegalStateException("STARTUP_FRAME0_BOOM")
        var closed = false
        val fatalError = AtomicReference<Throwable?>(null)
        var nativeCallbackDepth = 0
        var nativeShown = false
        var onReadyCalled = false
        var exceptionHandlerCalled = false
        var teardownCalled = false

        lateinit var queue: UiWindowMutationQueue
        lateinit var coordinator: WindowVisibilityCoordinator
        queue = UiWindowMutationQueue(
            isOnUiThread = { true },
            dispatchToUiThread = { error("UI-thread test") },
            isUnsafeNow = { false },
            isClosed = { closed },
            onException = { t ->
                if (fatalError.get() != null) {
                    if (nativeCallbackDepth == 0) {
                        throw t
                    }
                } else {
                    exceptionHandlerCalled = true
                }
            },
        )
        coordinator = WindowVisibilityCoordinator(queue = queue, isClosed = { closed })

        fun failWindow(t: Throwable) {
            fatalError.compareAndSet(null, t)
            closed = true
            queue.clear()
        }

        fun applyVisible(want: Boolean, expectedGen: Long) {
            if (!coordinator.isCurrent(want, expectedGen)) return
            try {
                if (!want) {
                    nativeShown = false
                    return
                }
                // Simulate first-frame callback throwing during serialized startup show
                throw boom
            } catch (t: Throwable) {
                failWindow(t)
                throw t
            }
        }

        val thrown = assertThrows(IllegalStateException::class.java) {
            try {
                coordinator.requestVisible(true, ::applyVisible)
                fatalError.get()?.let { throw it }
                if (!closed) {
                    onReadyCalled = true
                }
            } finally {
                teardownCalled = true
            }
        }

        assertSame(boom, thrown)
        assertTrue(closed, "Window must be marked closed on startup failure")
        assertFalse(nativeShown, "Hidden window must not be shown when Frame 0 throws")
        assertFalse(onReadyCalled, "onReady must not run after startup failure")
        assertFalse(exceptionHandlerCalled, "Fatal startup failure must propagate instead of being logged & swallowed")
        assertTrue(teardownCalled, "Outer teardown finally block must run")
        assertFalse(queue.hasPending())

        // Also verify fatal failure while inside a native FFM upcall (nativeCallbackDepth > 0):
        // must NOT throw across the native callback boundary, but must record fatalError & close
        // so the outer loop immediately tears down and surfaces the exception.
        closed = false
        fatalError.set(null)
        exceptionHandlerCalled = false
        nativeCallbackDepth = 1
        coordinator.requestVisible(true, ::applyVisible) // does NOT throw across FFM
        nativeCallbackDepth = 0
        assertTrue(closed)
        assertSame(boom, fatalError.get())
        assertFalse(exceptionHandlerCalled)
        assertFalse(queue.hasPending())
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
