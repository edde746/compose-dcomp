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
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.Surface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackNavigationKeyInputTest {

    private class Harness(consumeEscapeInPopup: Boolean = false) : AutoCloseable {
        var popupOpen by mutableStateOf(true)
        var preeditActive = false
        val components = WindowArchitectureComponents()
        private val platformContext = object : PlatformContext by PlatformContext.Empty() {
            override val architectureComponentsOwner = components.owner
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

        private fun send(type: KeyEventType) = scene.sendKeyEvent(KeyEvent(Key.Escape, type), components.backInput) {
            preeditActive.also { preeditActive = false }
        }

        /** Escape key-down; the popup state is read right after it, before the key-up. */
        fun escapeDown(): Boolean = send(KeyEventType.KeyDown).also { frames() }

        fun escapeUp() {
            send(KeyEventType.KeyUp)
            frames()
        }

        override fun close() {
            scene.close()
            recomposer.close()
            surface.close()
            components.dispose()
        }
    }

    @Test
    fun `unconsumed Escape dismisses a dismissOnBackPress popup`() = Harness().use { h ->
        assertTrue(h.popupOpen)
        assertTrue(h.escapeDown(), "Escape should be handled by back navigation")
        assertFalse(h.popupOpen, "popup must close on Escape key-down")
        h.escapeUp()
    }

    @Test
    fun `Escape consumed by content does not reach back navigation`() = Harness(consumeEscapeInPopup = true).use { h ->
        assertTrue(h.escapeDown())
        h.escapeUp()
        assertTrue(h.popupOpen, "consumed Escape must not dismiss the popup")
    }

    @Test
    fun `Escape that cancels a preedit leaves the popup open and the next one dismisses it`() = Harness().use { h ->
        h.preeditActive = true
        assertTrue(h.escapeDown(), "the preedit cancellation consumes Escape")
        h.escapeUp()
        assertTrue(h.popupOpen, "cancelling composition must not dismiss the popup")
        assertTrue(h.escapeDown())
        assertFalse(h.popupOpen, "the next Escape dismisses the popup")
    }

    @Test
    fun `disposing the window components destroys the owner and clears its view models once`() {
        CountingViewModel.cleared = 0
        val components = WindowArchitectureComponents()
        ViewModelProvider.create(
            components.owner.viewModelStore,
            viewModelFactory { initializer { CountingViewModel() } },
        )[CountingViewModel::class]
        assertEquals(Lifecycle.State.RESUMED, components.owner.lifecycle.currentState)
        components.dispose()
        assertEquals(Lifecycle.State.DESTROYED, components.owner.lifecycle.currentState)
        assertEquals(1, CountingViewModel.cleared)
    }
}

class CountingViewModel : ViewModel() {
    override fun onCleared() {
        cleared++
    }

    companion object {
        var cleared = 0
    }
}
