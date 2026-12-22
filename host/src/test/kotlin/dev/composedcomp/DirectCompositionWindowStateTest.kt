package dev.composedcomp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DirectCompositionWindowStateTest {

    @Test
    fun `setIconBgra hands the window the icon size asked for, both by default`() {
        val state = DirectCompositionWindowState()
        val backend = RecordingBackend()
        state.attach(backend)
        state.setIconBgra(ByteArray(4), width = 1, height = 1)
        state.setIconBgra(ByteArray(8), width = 2, height = 1, size = WindowIconSize.Small)
        state.setIconBgra(ByteArray(12), width = 3, height = 1, size = WindowIconSize.Big)
        assertEquals(listOf("icon Both 1", "icon Small 2", "icon Big 3"), backend.calls)
        assertEquals(2, state.smallIcon?.width, "a later window gets each slot's own image")
        assertEquals(3, state.bigIcon?.width)
    }

    @Test
    fun `the shell's theme is kept apart from the apps' theme`() {
        val state = DirectCompositionWindowState()
        assertEquals(WindowSystemTheme.Unknown, state.shellTheme)
        state.shellTheme = WindowSystemTheme.Light
        state.systemTheme = WindowSystemTheme.Dark
        assertEquals(WindowSystemTheme.Light, state.shellTheme)
    }

    private class RecordingBackend(var placement: WindowPlacementSnapshot? = null) : WindowBackend {
        val calls = mutableListOf<String>()
        var activation: ActivationRequest? = null

        override fun setTitle(title: String) { calls.add("title $title") }
        override fun setPlacementMode(mode: WindowPlacementMode) { calls.add("mode $mode") }
        override fun setAlwaysOnTop(enabled: Boolean) { calls.add("top $enabled") }
        override fun setDarkTitleBar(enabled: Boolean) { calls.add("dark $enabled") }
        override fun setMinMaxSize(limits: WindowSizeLimits) { calls.add("limits ${limits.minWidth}") }
        override fun setIcon(icon: WindowIcon, size: WindowIconSize) { calls.add("icon $size ${icon.width}") }
        override fun setClientBounds(bounds: WindowClientBounds) { calls.add("bounds ${bounds.width}") }
        override fun restorePlacement(snapshot: WindowPlacementSnapshot) { calls.add("restore ${snapshot.mode}") }
        override fun capturePlacement(): WindowPlacementSnapshot? = placement
        override fun visibilityChanged() { calls.add("visibility") }
        override fun bringToFront(request: ActivationRequest) { activation = request }
        override fun close() { calls.add("close") }
    }

    private val snapshot = WindowPlacementSnapshot(10, 20, 640, 480, WindowPlacementMode.Maximized)

    @Test
    fun `everything set before the window exists is kept for its creation`() {
        val state = DirectCompositionWindowState(initialVisible = false)
        val pixels = ByteArray(4) { 7 }
        state.title = "early"
        state.setMinMaxSizePx(minWidthPx = 300)
        state.setIconBgra(pixels, 1, 1)
        pixels.fill(0)
        state.restorePlacement(snapshot)
        state.setClientBoundsPx(widthPx = 800, heightPx = 600)
        state.bringToFront("token")

        val requests = state.attach(RecordingBackend())

        assertEquals("early", state.title)
        assertEquals(300, state.sizeLimits?.minWidth)
        assertContentEquals(ByteArray(4) { 7 }, state.smallIcon?.bgra)
        assertSame(state.smallIcon, state.bigIcon, "one image for both icons")
        assertEquals(snapshot, state.retainedPlacement())
        assertEquals(WindowPlacementMode.Maximized, state.placementMode)
        assertEquals(800, requests.clientBounds?.width)
        assertEquals("token", requests.activation?.token)
        assertTrue(state.isVisible, "bringToFront shows a hidden window")
    }

    @Test
    fun `hiding before the window exists cancels an earlier activation`() {
        val state = DirectCompositionWindowState()
        state.bringToFront()
        state.isVisible = false
        state.isVisible = true
        assertNull(state.attach(RecordingBackend()).activation)
    }

    @Test
    fun `a later hide is distinguishable from the visibility an activation asked for`() {
        val state = DirectCompositionWindowState()
        val backend = RecordingBackend()
        state.attach(backend)

        state.bringToFront()
        assertEquals(backend.activation?.hideCount, state.visibility.hideCount)

        // The window ends up visible again, but the activation queued before the hide is void.
        state.isVisible = false
        state.isVisible = true
        assertTrue(state.visibility.visible)
        assertFalse(backend.activation?.hideCount == state.visibility.hideCount)
    }

    @Test
    fun `placement without a window is the last real one or nothing`() {
        val state = DirectCompositionWindowState()
        assertNull(state.capturePlacement())

        val live = WindowPlacementSnapshot(1, 2, 3, 4, WindowPlacementMode.Normal)
        val backend = RecordingBackend(placement = live)
        state.attach(backend)
        assertEquals(live, state.capturePlacement())

        val atTeardown = WindowPlacementSnapshot(5, 6, 7, 8, WindowPlacementMode.Normal)
        state.detach(atTeardown)
        assertEquals(atTeardown, state.capturePlacement())

        // The next window starts in the mode requested since.
        state.placementMode = WindowPlacementMode.Fullscreen
        assertEquals(atTeardown.copy(mode = WindowPlacementMode.Fullscreen), state.capturePlacement())
    }

    @Test
    fun `a failed start keeps every request for the retry and a successful one consumes them`() {
        val state = DirectCompositionWindowState()
        state.restorePlacement(snapshot)
        state.setClientBoundsPx(widthPx = 800, heightPx = 600)
        state.bringToFront("token")
        state.attach(RecordingBackend())
        state.detach(finalPlacement = null)
        assertEquals(snapshot, state.capturePlacement())

        val retry = state.attach(RecordingBackend())
        assertEquals(800, retry.clientBounds?.width)
        assertEquals("token", retry.activation?.token)

        state.onStarted()
        state.detach(snapshot)
        val next = state.attach(RecordingBackend())
        assertNull(next.clientBounds)
        assertNull(next.activation)
    }

    @Test
    fun `changes reach the live window and stop after it closed`() {
        val state = DirectCompositionWindowState(initialTitle = "a")
        state.close()
        val backend = RecordingBackend()
        state.attach(backend)
        state.title = "a"
        state.title = "b"
        state.placementMode = WindowPlacementMode.Maximized
        state.isVisible = false
        state.close()
        state.detach(finalPlacement = null)
        state.title = "c"
        assertEquals(listOf("title b", "mode Maximized", "visibility", "close"), backend.calls)
    }

    @Test
    fun `invalid arguments are rejected before they reach the OS`() {
        val state = DirectCompositionWindowState()
        assertFailsWith<IllegalArgumentException> { DirectCompositionConfig(widthDp = 0) }
        assertFailsWith<IllegalArgumentException> { DirectCompositionConfig(heightDp = -5) }
        assertFailsWith<IllegalArgumentException> { state.restorePlacement(snapshot.copy(width = 0)) }
        // 65536 * 65536 * 4 overflows Int to 0.
        assertFailsWith<IllegalArgumentException> { state.setIconBgra(ByteArray(16), 65536, 65536) }
        assertFailsWith<IllegalArgumentException> { state.setIconBgra(ByteArray(4), 2, 2) }
        assertFailsWith<IllegalArgumentException> { state.setIconBgra(ByteArray(4), 2, 2, WindowIconSize.Small) }
        // Fatal protocol error on Wayland.
        assertFailsWith<IllegalArgumentException> { state.setMinMaxSizePx(800, 600, 400, 0) }
        state.setMinMaxSizePx(minWidthPx = 800, maxWidthPx = 0)
        assertNotNull(state.sizeLimits)
    }
}
