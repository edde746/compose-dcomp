package dev.composedcomp.internal

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.composedcomp.ClientSideWindowFrame
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.FrameTelemetry
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.WindowResizeEdge
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.Surface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScenePointersTest {

    /** A headless scene of [width]×[height] px fed through one [ScenePointers], as the host does. */
    private class Harness(width: Int = 400, height: Int = 100, content: @Composable Harness.() -> Unit) : AutoCloseable {
        /** Presses the content saw, by pointer type (a phantom press would show up here). */
        val presses = HashMap<PointerType, Int>()
        /** Whether each pointer type was pressed in the last event the content saw. */
        val pressed = HashMap<PointerType, Boolean>()
        private val mods = PointerKeyboardModifiers()
        private var time = 0L

        init {
            registerSkikoComposeImplementation()
        }

        private val recomposer = FrameRecomposer(Dispatchers.Unconfined) {}
        private val scene = CanvasLayersComposeScene(
            frameRecomposer = recomposer,
            density = Density(1f),
            size = IntSize(width, height),
            platformContext = PlatformContext.Empty(),
        )
        private val pointers = ScenePointers(scene)
        private val surface = Surface.makeRasterN32Premul(width, height)

        init {
            scene.setContent {
                Box(
                    Modifier.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                for (change in event.changes) {
                                    if (change.pressed && !change.previousPressed) {
                                        presses[change.type] = (presses[change.type] ?: 0) + 1
                                    }
                                    pressed[change.type] = change.pressed
                                }
                            }
                        }
                    },
                ) { content() }
            }
            frames()
        }

        fun frames(count: Int = 1) = repeat(count) {
            time += 16
            recomposer.performFrame(time * 1_000_000L)
            scene.measureAndLayout()
            scene.draw(surface.canvas.asComposeCanvas())
        }

        fun touch(phase: Int, x: Float, y: Float = 50f, id: Int = 0): Boolean {
            time += 16
            return pointers.sendTouch(id, phase, Offset(x, y), 1f, mods, time).also { frames() }
        }

        fun mouse(
            type: PointerEventType,
            x: Float,
            y: Float = 50f,
            held: Boolean = false,
            button: PointerButton? = null,
            wheel: Offset = Offset.Zero,
        ): Boolean {
            time += 16
            val buttons = if (held) PointerButtons(isPrimaryPressed = true) else PointerButtons()
            return pointers.sendMouse(type, Offset(x, y), buttons, mods, time, scrollDelta = wheel, button = button)
                .also { frames() }
        }

        fun click(x: Float, y: Float = 50f) {
            mouse(PointerEventType.Press, x, y, held = true, button = PointerButton.Primary)
            mouse(PointerEventType.Release, x, y, button = PointerButton.Primary)
        }

        fun cancel() {
            pointers.cancel()
            frames()
        }

        override fun close() {
            scene.close()
            recomposer.close()
            surface.close()
        }
    }

    /** A 400×100 px horizontally scrolling row of 100×100 px cells; cell i spans x 100i..100i+100. */
    private class Posters {
        val clicks = IntArray(10)
        val hovered = BooleanArray(10)
        val scroll = ScrollState(0)
        val content: @Composable Harness.() -> Unit = {
            Row(Modifier.horizontalScroll(scroll)) {
                repeat(10) { i ->
                    val source = remember { MutableInteractionSource() }
                    hovered[i] = source.collectIsHoveredAsState().value
                    Box(Modifier.size(100.dp).hoverable(source).clickable { clicks[i]++ })
                }
            }
        }
    }

    @Test
    fun `a mouse move while a finger is down keeps the touch down and the drag scrolls`() {
        val p = Posters()
        Harness(content = p.content).use { h ->
            h.touch(1, 150f)
            h.mouse(PointerEventType.Enter, 300f)
            h.mouse(PointerEventType.Move, 310f)
            assertEquals(true, h.pressed[PointerType.Touch], "the finger is still down after the mouse moved")
            for (x in 140 downTo -50 step 10) h.touch(2, x.toFloat())
            h.touch(3, -50f)
            assertEquals(0, p.clicks.sum(), "a drag is not a tap")
            assertTrue(p.scroll.value > 0, "the drag scrolls the row")
        }
    }

    @Test
    fun `a mouse press during a touch is dropped with its release and never comes back as a phantom press`() {
        val p = Posters()
        Harness(content = p.content).use { h ->
            h.touch(1, 50f)
            assertFalse(h.mouse(PointerEventType.Press, 250f, held = true, button = PointerButton.Primary), "dropped: no gesture")
            h.touch(3, 50f)
            assertEquals(1, p.clicks[0], "the finger's tap")
            h.mouse(PointerEventType.Move, 260f, held = true) // button still down after the finger lifted
            h.mouse(PointerEventType.Release, 260f, button = PointerButton.Primary)
            assertEquals(null, h.presses[PointerType.Mouse], "the scene never sees the dropped mouse press")
            assertEquals(0, p.clicks[2])
            h.click(250f)
            assertEquals(1, p.clicks[2], "the mouse works again once its buttons are up")
        }
    }

    @Test
    fun `a touch while a mouse button is held is dropped and the mouse click completes`() {
        val p = Posters()
        Harness(content = p.content).use { h ->
            h.mouse(PointerEventType.Enter, 50f)
            assertTrue(h.mouse(PointerEventType.Press, 50f, held = true, button = PointerButton.Primary))
            assertFalse(h.touch(1, 250f, id = 3), "dropped: no gesture")
            h.touch(3, 250f, id = 3)
            assertEquals(true, h.pressed[PointerType.Mouse], "the mouse button is still down after the touch")
            assertEquals(0, p.clicks[2], "the touch was dropped")
            h.mouse(PointerEventType.Release, 50f, button = PointerButton.Primary)
            assertEquals(1, p.clicks[0])
        }
    }

    @Test
    fun `a mouse drag that leaves the window stays pressed until its real release`() {
        val p = Posters()
        Harness(content = p.content).use { h ->
            h.mouse(PointerEventType.Enter, 50f)
            h.mouse(PointerEventType.Press, 50f, held = true, button = PointerButton.Primary)
            h.mouse(PointerEventType.Exit, 50f) // the host's Exit carries no button state
            assertEquals(true, h.pressed[PointerType.Mouse], "leaving the window does not release the drag")
            assertFalse(h.touch(1, 250f, id = 4), "a finger can't take over while the mouse is held")
            h.touch(3, 250f, id = 4)
            h.mouse(PointerEventType.Enter, 50f, held = true)
            h.mouse(PointerEventType.Release, 50f, button = PointerButton.Primary)
            assertEquals(1, h.presses[PointerType.Mouse], "re-entering with the button down is not a new press")
            assertEquals(1, p.clicks[0], "the drag's own release completes its click")
            assertEquals(0, p.clicks[2])
        }
    }

    @Test
    fun `after a cancel a touch does not resurrect the held mouse and late contacts stay dropped`() {
        val p = Posters()
        Harness(content = p.content).use { h ->
            h.mouse(PointerEventType.Enter, 50f)
            h.mouse(PointerEventType.Press, 50f, held = true, button = PointerButton.Primary)
            h.cancel() // capture or focus lost with the button down
            h.touch(1, 250f, id = 5)
            h.touch(3, 250f, id = 5)
            assertEquals(1, h.presses[PointerType.Mouse], "no synthetic mouse press after the cancel")
            assertEquals(1, p.clicks[2], "the touch taps")
            h.mouse(PointerEventType.Move, 60f, held = true)
            h.mouse(PointerEventType.Release, 60f, button = PointerButton.Primary)
            assertEquals(1, h.presses[PointerType.Mouse], "the still-held button does not press again")
            assertEquals(0, p.clicks[0], "the cancelled mouse press never clicks")

            h.touch(1, 350f, id = 7)
            h.cancel()
            h.touch(2, 350f, id = 7)
            h.touch(3, 350f, id = 7)
            assertEquals(0, p.clicks[3], "a contact's move and up after a cancel without a new down are dropped")
        }
    }

    @Test
    fun `a mouse click dropped during a touch does not swallow the next stationary click in either release order`() {
        for (releaseDuringTouch in listOf(true, false)) {
            val p = Posters()
            Harness(content = p.content).use { h ->
                h.mouse(PointerEventType.Move, 250f)
                h.touch(1, 50f)
                h.mouse(PointerEventType.Press, 250f, held = true, button = PointerButton.Primary)
                if (releaseDuringTouch) h.mouse(PointerEventType.Release, 250f, button = PointerButton.Primary)
                h.touch(3, 50f)
                if (!releaseDuringTouch) h.mouse(PointerEventType.Release, 250f, button = PointerButton.Primary)
                assertEquals(0, p.clicks[2], "the dropped click does nothing (releaseDuringTouch=$releaseDuringTouch)")
                assertTrue(h.mouse(PointerEventType.Press, 250f, held = true, button = PointerButton.Primary), "the next press reaches the scene (releaseDuringTouch=$releaseDuringTouch)")
                h.mouse(PointerEventType.Release, 250f, button = PointerButton.Primary)
                assertEquals(1, p.clicks[2], "the next click without moving clicks (releaseDuringTouch=$releaseDuringTouch)")
            }
        }
    }

    @Test
    fun `hover leaves when a finger goes down and comes back where the mouse is when the last finger lifts`() {
        val p = Posters()
        Harness(content = p.content).use { h ->
            h.mouse(PointerEventType.Enter, 50f)
            assertTrue(p.hovered[0])
            h.touch(1, 350f)
            assertFalse(p.hovered[0], "the touch ends the mouse's hover")
            h.mouse(PointerEventType.Move, 150f) // dropped while the finger is down
            h.touch(3, 350f)
            assertFalse(p.hovered[0])
            assertTrue(p.hovered[1], "hover is restored at the mouse's current position")

            h.touch(1, 350f)
            h.mouse(PointerEventType.Exit, 150f)
            h.touch(3, 350f)
            assertEquals(0, p.hovered.count { it }, "a mouse that left during the touch hovers nothing")
            h.mouse(PointerEventType.Enter, 250f)
            assertTrue(p.hovered[2])

            h.touch(1, 350f)
            h.cancel()
            assertTrue(p.hovered[2], "a cancelled touch hands hover back too")
        }
    }

    @Test
    fun `the wheel is dropped while a finger is down and scrolls only the control under it by one notch after`() {
        val left = ScrollState(0)
        val right = ScrollState(0)
        val content: @Composable Harness.() -> Unit = {
            Row {
                for (state in listOf(left, right)) {
                    Column(Modifier.size(200.dp, 100.dp).verticalScroll(state)) { Box(Modifier.size(200.dp, 2000.dp)) }
                }
            }
        }
        val oneNotch = Harness(content = content).use { h ->
            h.mouse(PointerEventType.Move, 300f)
            h.mouse(PointerEventType.Scroll, 300f, wheel = Offset(0f, 1f))
            h.frames(60)
            right.value.also { assertTrue(it > 0) }
        }
        left.dispatchRawDelta(-left.value.toFloat())
        right.dispatchRawDelta(-right.value.toFloat())
        Harness(content = content).use { h ->
            h.touch(1, 100f)
            h.mouse(PointerEventType.Move, 300f)
            h.mouse(PointerEventType.Scroll, 300f, wheel = Offset(0f, 1f))
            h.frames(60)
            assertEquals(0, left.value, "the touched control does not take the wheel")
            assertEquals(0, right.value, "the wheel is dropped while the finger is down")
            h.touch(3, 100f)
            h.mouse(PointerEventType.Move, 300f)
            h.mouse(PointerEventType.Scroll, 300f, wheel = Offset(0f, 1f))
            h.frames(60)
            assertEquals(0, left.value)
            assertEquals(oneNotch, right.value, "one notch scrolls one notch")
        }
    }

    @Test
    fun `a mouse press elsewhere while a finger rests on the title bar cannot maximize or move the window`() {
        val scope = FakeWindowScope()
        val frame: @Composable Harness.() -> Unit = {
            ClientSideWindowFrame(scope, resizable = true, onCloseRequest = {}) { Box(Modifier.fillMaxSize()) }
        }
        Harness(400, 200, frame).use { h ->
            h.touch(1, 150f, 20f, id = 2) // stationary finger on the title
            h.click(150f, 150f)
            h.click(150f, 150f)
            h.touch(3, 150f, 20f, id = 2)
            assertEquals(WindowPlacementMode.Normal, scope.windowState.placementMode)
            assertEquals(0, scope.moves)
        }
        Harness(400, 200, frame).use { h ->
            h.mouse(PointerEventType.Move, 150f, 20f)
            h.click(150f, 20f)
            h.click(150f, 20f)
            assertEquals(WindowPlacementMode.Maximized, scope.windowState.placementMode, "a real title double-click still maximizes")
        }
    }

    @Test
    fun `a click on a title bar button leaves keyboard focus in the content`() {
        val scope = FakeWindowScope()
        val requester = FocusRequester()
        var focused = false
        Harness(400, 200, {
            ClientSideWindowFrame(scope, resizable = true, onCloseRequest = {}) {
                Box(Modifier.fillMaxSize().focusRequester(requester).onFocusChanged { focused = it.isFocused }.focusable())
            }
        }).use { h ->
            requester.requestFocus()
            h.frames()
            assertTrue(focused)
            h.mouse(PointerEventType.Move, 334f, 20f)
            h.click(334f, 20f)
            assertEquals(WindowPlacementMode.Maximized, scope.windowState.placementMode)
            assertTrue(focused)
        }
    }

    @OptIn(UnsafeNativeHandleApi::class)
    private class FakeWindowScope : DirectCompositionWindowScope {
        override val windowState = DirectCompositionWindowState()
        var moves = 0
        override fun startWindowMove() { moves++ }
        override fun startWindowResize(edge: WindowResizeEdge) = error("resize")
        override fun showWindowMenu(xPx: Int, yPx: Int) = error("menu")
        override fun createPlane(layer: CompositionPlaneLayer, zOrder: Int): CompositionPlane = error("unused")
        override fun recreateGraphics(preferWarp: Boolean) = Unit
        override fun addGraphicsLifecycleListener(onBeforeRelease: () -> Unit, onAfterRecreate: () -> Unit) = AutoCloseable {}
        override fun getClipboardText(): String? = null
        override fun setClipboardText(text: String) = true
        override fun getClientRectScreenPx() = intArrayOf(0, 0, 400, 200)
        override fun runOnUiThread(block: () -> Unit) = block()
        override fun sendKeyEvent(event: KeyEvent) = false
        override fun requestCommit() = Unit
        override fun addOnFramePresentedListener(listener: (FrameTelemetry) -> Unit) = AutoCloseable {}

        @UnsafeNativeHandleApi override val nativeDisplayHandle = 0L

        @UnsafeNativeHandleApi override val nativeSurfaceHandle = 0L

        @UnsafeNativeHandleApi override val d3d12DeviceHandle = 0L

        @UnsafeNativeHandleApi override val d3d12CommandQueueHandle = 0L
    }
}
