package dev.composedcomp.internal

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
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
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.Surface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ScenePointersTest {

    /** A 400×100 px horizontally scrolling row of 100×100 px clickable cells; cell 0 starts at x 0. */
    private class Harness : AutoCloseable {
        var clicks = 0
        val scroll = ScrollState(0)
        /** Whether each pointer type was pressed in the last event the content saw. */
        val pressed = HashMap<PointerType, Boolean>()
        private val pointers = ScenePointers()
        private val mods = PointerKeyboardModifiers()
        private var time = 0L

        init {
            registerSkikoComposeImplementation()
        }

        private val recomposer = FrameRecomposer(Dispatchers.Unconfined) {}
        private val scene = CanvasLayersComposeScene(
            frameRecomposer = recomposer,
            density = Density(1f),
            size = IntSize(400, 100),
            platformContext = PlatformContext.Empty(),
        )
        private val surface = Surface.makeRasterN32Premul(400, 100)

        init {
            scene.setContent {
                Row(
                    Modifier
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    for (change in event.changes) pressed[change.type] = change.pressed
                                }
                            }
                        }
                        .horizontalScroll(scroll),
                ) {
                    repeat(10) {
                        Box(Modifier.size(100.dp).clickable { clicks++ })
                    }
                }
            }
            frame()
        }

        private fun frame() {
            time += 16
            recomposer.performFrame(time * 1_000_000L)
            scene.measureAndLayout()
            scene.draw(surface.canvas.asComposeCanvas())
        }

        fun touch(phase: Int, x: Float, id: Int = 0) {
            time += 16
            pointers.sendTouch(scene, id, phase, Offset(x, 50f), 1f, mods, time)
            frame()
        }

        fun mouse(type: PointerEventType, x: Float, held: Boolean = false, button: PointerButton? = null) {
            time += 16
            val buttons = if (held) PointerButtons(isPrimaryPressed = true) else PointerButtons()
            pointers.sendMouse(scene, type, Offset(x, 50f), buttons, mods, time, button = button)
            frame()
        }

        override fun close() {
            scene.close()
            recomposer.close()
            surface.close()
        }
    }

    @Test
    fun `a mouse move while a finger is down keeps the touch down and the drag scrolls`() = Harness().use { h ->
        h.touch(1, 50f)
        h.mouse(PointerEventType.Enter, 300f)
        h.mouse(PointerEventType.Move, 310f)
        assertEquals(true, h.pressed[PointerType.Touch], "the finger is still down after the mouse moved")
        for (x in 40 downTo -150 step 10) h.touch(2, x.toFloat())
        h.touch(3, -150f)
        assertEquals(0, h.clicks, "a drag is not a tap")
        assertTrue(h.scroll.value > 0, "the drag scrolls the row")
    }

    @Test
    fun `a finger touching while a mouse button is held keeps the mouse button down`() = Harness().use { h ->
        h.mouse(PointerEventType.Enter, 50f)
        h.mouse(PointerEventType.Press, 50f, held = true, button = PointerButton.Primary)
        h.touch(1, 250f, id = 3)
        h.touch(3, 250f, id = 3)
        assertEquals(true, h.pressed[PointerType.Mouse], "the mouse button is still down after the touch")
        assertEquals(1, h.clicks, "the tap on another cell clicks it")
        h.mouse(PointerEventType.Release, 50f, button = PointerButton.Primary)
        assertEquals(2, h.clicks, "the mouse click completes on release")
    }

    @Test
    fun `mouse-only click is unchanged`() = Harness().use { h ->
        h.mouse(PointerEventType.Enter, 50f)
        h.mouse(PointerEventType.Move, 60f)
        h.mouse(PointerEventType.Press, 60f, held = true, button = PointerButton.Primary)
        h.mouse(PointerEventType.Release, 60f, button = PointerButton.Primary)
        assertEquals(1, h.clicks)
        assertEquals(0, h.scroll.value)
    }

    @Test
    fun `touch-only tap clicks and touch-only drag scrolls`() = Harness().use { h ->
        h.touch(1, 50f)
        h.touch(3, 50f)
        assertEquals(1, h.clicks)
        h.touch(1, 50f)
        for (x in 40 downTo -150 step 10) h.touch(2, x.toFloat())
        h.touch(3, -150f)
        assertEquals(1, h.clicks)
        assertTrue(h.scroll.value > 0)
    }
}
