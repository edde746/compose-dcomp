package dev.composedcomp.internal

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.DefaultArchitectureComponentsOwner
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.Surface
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackNavigationKeyInputTest {

    private class Harness(consumeEscapeInPopup: Boolean) {
        var popupOpen by mutableStateOf(true)
        val backInput = BackNavigationKeyInput()
        private val owner = DefaultArchitectureComponentsOwner(enforceMainThread = false).apply {
            setLifecycleState(Lifecycle.State.RESUMED)
            navigationEventDispatcher.addInput(backInput)
        }
        private val platformContext = object : PlatformContext by PlatformContext.Empty() {
            override val architectureComponentsOwner = owner
        }
        init {
            registerSkikoComposeImplementation()
        }

        private val recomposer = FrameRecomposer(Dispatchers.Unconfined) {}
        val scene = CanvasLayersComposeScene(
            frameRecomposer = recomposer,
            size = IntSize(200, 200),
            platformContext = platformContext,
        )
        private val surface = Surface.makeRasterN32Premul(200, 200)
        private var time = 0L

        init {
            scene.setContent {
                if (popupOpen) {
                    Popup(
                        onDismissRequest = { popupOpen = false },
                        properties = PopupProperties(focusable = true, dismissOnBackPress = true),
                    ) {
                        val focus = FocusRequester()
                        Box(
                            Modifier.size(50.dp)
                                .focusRequester(focus)
                                .onKeyEvent { consumeEscapeInPopup && it.key == Key.Escape }
                                .focusable(),
                        )
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    }
                }
            }
            frames()
        }

        fun frames() = repeat(3) {
            time += 16_000_000L
            recomposer.performFrame(time)
            scene.measureAndLayout()
            scene.draw(surface.canvas.asComposeCanvas())
        }

        fun close() {
            scene.close()
            recomposer.close()
        }

        fun escape(): Boolean {
            val down = scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown), backInput)
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp), backInput)
            frames()
            return down
        }
    }

    @Test
    fun `unconsumed Escape dismisses a dismissOnBackPress popup`() {
        val h = Harness(consumeEscapeInPopup = false)
        assertTrue(h.popupOpen)
        assertTrue(h.escape(), "Escape should be handled by back navigation")
        assertFalse(h.popupOpen, "popup must close on Escape")
        h.close()
    }

    @Test
    fun `Escape consumed by content does not reach back navigation`() {
        val h = Harness(consumeEscapeInPopup = true)
        assertTrue(h.escape())
        assertTrue(h.popupOpen, "consumed Escape must not dismiss the popup")
        h.close()
    }
}
