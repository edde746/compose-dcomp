package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.IntSize
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionRunResult
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.FrameTelemetry
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowIconSize
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.WindowPlacementSnapshot
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

internal val windowSuite = listOf(
    HarnessTest("title, dark title bar and topmost reach the OS", body = ::osProperties),
    HarnessTest("small and big icons are set apart and never leak", body = ::win32Icons),
    HarnessTest("icon sizes on a Wayland toplevel", body = ::waylandIconSizes),
    HarnessTest("client size is clamped to min and max", body = ::minMaxClamp),
    HarnessTest("DPI change updates density and size", body = ::dpiChange),
    HarnessTest("size limits in dp follow the display's scale", body = ::dpLimitsFollowScale),
    HarnessTest("limits in dp set before the display's scale is known keep the size asked for", body = ::earlyDpLimits),
    HarnessTest("placement restored before run applies to the first frame", body = ::initialPlacement),
    HarnessTest("maximized start has no normal-size frame", body = ::maximizedStart),
    HarnessTest("maximized round trip keeps the restore size", body = { roundTrip(WindowPlacementMode.Maximized) }),
    HarnessTest("fullscreen round trip keeps the restore size", body = { roundTrip(WindowPlacementMode.Fullscreen) }),
    HarnessTest("fullscreen to maximized to normal keeps the restore size", body = ::fullscreenToMaximized),
    HarnessTest("fullscreen to minimized to normal keeps the restore rect", body = ::fullscreenToMinimized),
    HarnessTest("a fullscreen window moved by the shell still covers its monitor", body = ::fullscreenCoversMonitor),
    HarnessTest("maximized borderless window stays in the work area", body = ::borderlessMaximize),
    HarnessTest("off-screen placement comes back, on-screen slivers do not move", body = ::offScreenPlacement),
    HarnessTest("hide and show", body = ::hideAndShow),
    HarnessTest("rapid hide and show ends visible", body = ::rapidHideAndShow),
    HarnessTest("hiding from a key press while animating, then showing again", body = ::hideFromInput),
    HarnessTest("minimize request never stops drawing on Wayland", body = ::waylandMinimizeIsAdvisory),
    HarnessTest("hiding from the first frame callback keeps the window hidden", body = ::hideInFirstFrame),
    HarnessTest("an exception in the first frame callback ends the window", body = ::firstFrameFailure),
)

private fun harnessState(
    placementMode: WindowPlacementMode = WindowPlacementMode.Normal,
    visible: Boolean = true,
) = DirectCompositionWindowState(
    initialTitle = "compose-dcomp harness",
    initialPlacementMode = placementMode,
    initialVisible = visible,
)

@OptIn(UnsafeNativeHandleApi::class)
private fun osProperties() {
    windowsOnly()
    val state = DirectCompositionWindowState(initialTitle = "initial title", initialDarkTitleBar = false)
    harnessWindow(state = state) {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        check(Win32.windowText(hwnd) == "initial title") { "Initial title is '${Win32.windowText(hwnd)}'" }
        windowState.title = "updated title é 日本"
        eventually("the new title") { Win32.windowText(hwnd) == "updated title é 日本" }

        check(!Win32.isDarkTitleBar(hwnd)) { "Dark title bar is on although the state starts light" }
        windowState.darkTitleBar = true
        eventually("a dark title bar") { Win32.isDarkTitleBar(hwnd) }
        windowState.darkTitleBar = false
        eventually("a light title bar") { !Win32.isDarkTitleBar(hwnd) }

        fun isTopmost() = Win32.windowExStyle(hwnd) and Win32.WS_EX_TOPMOST != 0L
        check(!isTopmost()) { "Topmost before it was requested" }
        windowState.alwaysOnTop = true
        eventually("topmost") { isTopmost() }
        windowState.alwaysOnTop = false
        eventually("not topmost") { !isTopmost() }

    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun win32Icons() {
    windowsOnly()
    var last = emptyList<Long>()
    harnessWindow {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        fun big() = Win32.windowIcon(hwnd, big = true)
        fun small() = Win32.windowIcon(hwnd, big = false)

        val initial = big()
        windowState.setIconBgra(solidIcon(32, 32, 0x40), 32, 32)
        eventually("both icons from one image") { big() != 0L && big() != initial && small() != 0L && small() != big() }
        val bothBig = big()
        val bothSmall = small()
        windowState.setIconBgra(solidIcon(16, 16, 0x80), 16, 16, WindowIconSize.Small)
        eventually("the small icon alone") { small() != 0L && small() != bothSmall }
        check(big() == bothBig) { "Setting the small icon replaced the big one" }
        val ownSmall = small()
        windowState.setIconBgra(solidIcon(32, 32, 0xC0), 32, 32, WindowIconSize.Big)
        eventually("the big icon alone") { big() != 0L && big() != bothBig }
        check(small() == ownSmall) { "Setting the big icon replaced the small one" }

        // The icons are USER objects and their bitmaps GDI objects.
        val userBefore = Win32.guiObjects(user = true)
        val gdiBefore = Win32.guiObjects(user = false)
        repeat(40) {
            windowState.setIconBgra(solidIcon(32, 32, it), 32, 32)
            windowState.setIconBgra(solidIcon(16, 16, it), 16, 16, WindowIconSize.Small)
            windowState.setIconBgra(solidIcon(32, 32, it), 32, 32, WindowIconSize.Big)
            delay(5L)
        }
        eventually("120 replaced icons to be freed") {
            Win32.guiObjects(user = true) - userBefore <= 2 && Win32.guiObjects(user = false) - gdiBefore <= 2
        }
        last = listOf(big(), small())
        check(last.all(Win32::isIconAlive)) { "The window's icons are not live: $last" }
    }
    check(last.none(Win32::isIconAlive)) { "The window's icons outlived it" }
}

private fun minMaxClamp() {
    harnessWindow {
        awaitShown()
        requireClientSizing()
        windowState.setMinMaxSizePx(minWidthPx = 440, minHeightPx = 320, maxWidthPx = 700, maxHeightPx = 520)
        windowState.setClientBoundsPx(widthPx = 200, heightPx = 150)
        eventually("the minimum size") { windowState.sizePx == IntSize(440, 320) }
        windowState.setClientBoundsPx(widthPx = 1500, heightPx = 1000)
        eventually("the maximum size") { windowState.sizePx == IntSize(700, 520) }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun dpiChange() {
    windowsOnly()
    harnessWindow {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        val original = windowState.dpiScale
        val rect = Win32.windowRect(hwnd)
        val target = if (original == 1.5f) 1.25f else 1.5f
        val suggested = Bounds(rect.left, rect.top, rect.left + 900, rect.top + 640)
        Win32.sendDpiChanged(hwnd, (target * 96).roundToInt(), suggested)
        eventually("dpiScale $target") { abs(windowState.dpiScale - target) < 0.01f }
        check(Win32.windowRect(hwnd) == suggested) { "Expected the suggested rect $suggested, got ${Win32.windowRect(hwnd)}" }
        eventually("the matching client size") {
            Win32.clientRect(hwnd).let { IntSize(it.width, it.height) } == windowState.sizePx
        }
        Win32.sendDpiChanged(hwnd, (original * 96).roundToInt(), rect)
        eventually("the original dpiScale") { abs(windowState.dpiScale - original) < 0.01f }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun dpLimitsFollowScale() {
    if (!isWindows && !Compositor.isSway) skip("only sway can change the output's scale")
    harnessWindow {
        awaitShown()
        requireClientSizing()
        val original = windowState.dpiScale
        val other = if (original == 1.5f) 1.25f else 1.5f
        windowState.setMinMaxSizeDp(minWidthDp = 400, minHeightDp = 300)

        suspend fun shrinkAt(scale: Float) {
            if (isWindows) {
                // The rectangle Windows suggests is smaller than the limits. Sent from another thread, it arrives
                // between frames as Windows' own does.
                val hwnd = nativeSurfaceHandle
                val rect = Win32.windowRect(hwnd)
                val suggested = Bounds(rect.left, rect.top, rect.left + 200, rect.top + 150)
                withContext(Dispatchers.IO) { Win32.sendDpiChanged(hwnd, (scale * 96).roundToInt(), suggested) }
            } else {
                Compositor.swaymsg("output * scale $scale")
                eventually("dpiScale $scale") { abs(windowState.dpiScale - scale) < 0.01f }
                windowState.setClientBoundsPx(widthPx = 200, heightPx = 150)
            }
            val expected = IntSize((400 * scale).roundToInt(), (300 * scale).roundToInt())
            eventually("the minimum size $expected at scale $scale") { windowState.sizePx == expected }
        }
        try {
            shrinkAt(other)
        } finally {
            shrinkAt(original)
        }
    }
}

/** Before the first frame, a Wayland window knows only its output's scale rounded up: 2 for 1.5. */
private fun earlyDpLimits() {
    if (isWindows || !Compositor.isSway) skip("only sway can change the output's scale")
    val original = Regex("\"scale\"\\s*:\\s*([0-9.]+)").find(Compositor.swaymsg("-t", "get_outputs", "-r"))!!.groupValues[1]

    fun opensAt(expected: IntSize, state: DirectCompositionWindowState) {
        harnessWindow(state = state, config = harnessConfig(widthDp = 600, heightDp = 300)) {
            awaitShown()
            eventually("dpiScale 1.5") { abs(windowState.dpiScale - 1.5f) < 0.01f }
            eventually("the size $expected") { windowState.sizePx == expected }
            staysTrue("the size $expected") { windowState.sizePx == expected }
        }
    }
    Compositor.swaymsg("output * scale 1.5")
    try {
        // Within the limits at 1.5, too low at 2.
        val placed = harnessState()
        placed.restorePlacement(WindowPlacementSnapshot(0, 0, 900, 420, WindowPlacementMode.Normal))
        placed.setMinMaxSizeDp(minWidthDp = 400, minHeightDp = 240)
        opensAt(IntSize(900, 420), placed)

        // Limits that hold at every scale.
        val limited = harnessState()
        limited.setMinMaxSizeDp(minHeightDp = 340, maxWidthDp = 500)
        opensAt(IntSize(750, 510), limited)

        val limitedPx = harnessState()
        limitedPx.setMinMaxSizePx(minHeightPx = 480, maxWidthPx = 840)
        opensAt(IntSize(840, 480), limitedPx)
    } finally {
        Compositor.swaymsg("output * scale $original")
    }
}

private fun initialPlacement() {
    val wanted = WindowPlacementSnapshot(140, 110, 660, 420, WindowPlacementMode.Normal)
    val state = harnessState()
    state.restorePlacement(wanted)
    var firstFrame: IntSize? = null
    var live: WindowPlacementSnapshot? = null
    val result = harnessWindow(
        state = state,
        onFramePresented = { if (firstFrame == null) firstFrame = state.sizePx },
    ) {
        awaitShown()
        if (!isWindows && windowState.sizePx != IntSize(660, 420)) requireClientSizing()
        live = windowState.capturePlacement()
        staysTrue("the first frame's size") { windowState.sizePx == firstFrame }
    }
    val expected = if (isWindows) wanted else wanted.copy(x = 0, y = 0)
    check(live == expected) { "Expected $expected, got $live" }
    check(state.capturePlacement() == expected) { "After close: expected $expected, got ${state.capturePlacement()}" }
    check(isWindows || firstFrame == IntSize(660, 420)) { "First frame was $firstFrame" }
    check(result.telemetry.syncResizeCount == 0L) { "Resized ${result.telemetry.syncResizeCount} times after the first frame" }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun maximizedStart() {
    windowsOnly()
    val wanted = WindowPlacementSnapshot(120, 100, 640, 420, WindowPlacementMode.Maximized)
    val state = harnessState()
    state.restorePlacement(wanted)
    var firstFrame: IntSize? = null
    val result = harnessWindow(
        state = state,
        onFramePresented = { if (firstFrame == null) firstFrame = state.sizePx },
    ) {
        awaitShown()
        check(Win32.isZoomed(nativeSurfaceHandle)) { "Not maximized" }
        check(windowState.capturePlacement() == wanted) { "Expected $wanted, got ${windowState.capturePlacement()}" }
        staysTrue("the maximized size of the first frame") { windowState.sizePx == firstFrame }
    }
    check(result.telemetry.syncResizeCount == 0L) { "Resized ${result.telemetry.syncResizeCount} times after the first frame" }
}

/** Requests [mode]; skips when a Wayland compositor does not implement it. */
private suspend fun DirectCompositionWindowScope.enter(mode: WindowPlacementMode) {
    windowState.placementMode = mode
    val confirmed = runCatching {
        eventually("$mode", if (isWindows) 5_000L else 2_000L) { windowState.confirmedPlacementMode == mode }
    }
    if (confirmed.isFailure) {
        if (isWindows) confirmed.getOrThrow() else skip("the compositor does not implement $mode")
    }
}

private suspend fun DirectCompositionWindowScope.normalPlacement(): WindowPlacementSnapshot =
    checkNotNull(windowState.capturePlacement()).also { check(it.mode == WindowPlacementMode.Normal) { "Not normal: $it" } }

private suspend fun DirectCompositionWindowScope.requireRestoreRect(normal: WindowPlacementSnapshot, mode: WindowPlacementMode) {
    val now = windowState.capturePlacement()
    check(now == normal.copy(mode = mode)) { "While $mode expected the restore rect of $normal, got $now" }
}

private suspend fun DirectCompositionWindowScope.returnToNormal(normal: WindowPlacementSnapshot, size: IntSize) {
    enter(WindowPlacementMode.Normal)
    eventually("the original client size $size") { windowState.sizePx == size }
    requireRestoreRect(normal, WindowPlacementMode.Normal)
}

private fun roundTrip(mode: WindowPlacementMode) {
    harnessWindow {
        awaitShown()
        val normal = normalPlacement()
        val size = windowState.sizePx
        enter(mode)
        eventually("a larger client area") { windowState.sizePx.width > size.width && windowState.sizePx.height > size.height }
        requireRestoreRect(normal, mode)
        returnToNormal(normal, size)
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun fullscreenToMaximized() {
    harnessWindow {
        awaitShown()
        val normal = normalPlacement()
        val size = windowState.sizePx
        val osRect = if (isWindows) Win32.windowRect(nativeSurfaceHandle) else null
        enter(WindowPlacementMode.Fullscreen)
        requireRestoreRect(normal, WindowPlacementMode.Fullscreen)
        enter(WindowPlacementMode.Maximized)
        requireRestoreRect(normal, WindowPlacementMode.Maximized)
        if (isWindows) {
            check(Win32.isZoomed(nativeSurfaceHandle)) { "Not maximized" }
            val restore = Win32.normalPosition(nativeSurfaceHandle)
            check(restore == Bounds(normal.x, normal.y, normal.x + normal.width, normal.y + normal.height)) {
                "Windows would restore to $restore instead of $normal"
            }
            check(Win32.windowStyle(nativeSurfaceHandle) and Win32.WS_CAPTION == Win32.WS_CAPTION) { "Title bar did not come back" }
        }
        returnToNormal(normal, size)
        if (isWindows) {
            check(Win32.windowRect(nativeSurfaceHandle) == osRect) {
                "Expected $osRect, got ${Win32.windowRect(nativeSurfaceHandle)}"
            }
        }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun fullscreenToMinimized() {
    windowsOnly()
    harnessWindow {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        val normal = normalPlacement()
        val size = windowState.sizePx
        val osRect = Win32.windowRect(hwnd)
        enter(WindowPlacementMode.Fullscreen)
        check(Win32.windowStyle(hwnd) and Win32.WS_CAPTION == 0L) { "Fullscreen window still has a title bar" }
        enter(WindowPlacementMode.Minimized)
        check(Win32.isIconic(hwnd)) { "Not minimized" }
        requireRestoreRect(normal, WindowPlacementMode.Minimized)
        returnToNormal(normal, size)
        check(!Win32.isIconic(hwnd) && Win32.windowRect(hwnd) == osRect) { "Expected $osRect, got ${Win32.windowRect(hwnd)}" }
    }
}

/** Win+Shift+Arrow moves a window to another monitor at its old size, as `MoveWindow` does here on one monitor. */
@OptIn(UnsafeNativeHandleApi::class)
private fun fullscreenCoversMonitor() {
    windowsOnly()
    harnessWindow {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        val normal = normalPlacement()
        val size = windowState.sizePx
        enter(WindowPlacementMode.Fullscreen)
        val monitor = Win32.primaryMonitor().full
        Win32.moveWindow(hwnd, monitor.left + 60, monitor.top + 40, 800, 600)
        check(Win32.windowRect(hwnd) == monitor) { "Expected $monitor, got ${Win32.windowRect(hwnd)}" }
        requireRestoreRect(normal, WindowPlacementMode.Fullscreen)
        returnToNormal(normal, size)
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun borderlessMaximize() {
    windowsOnly()
    val monitor = Win32.primaryMonitor()
    if (monitor.work == monitor.full) skip("the primary monitor has no taskbar, work area and monitor are equal")
    fun DirectCompositionWindowScope.requireWorkArea() {
        val rect = Win32.windowRect(nativeSurfaceHandle)
        check(rect == monitor.work) { "Expected the work area ${monitor.work}, got $rect" }
    }
    harnessWindow(config = harnessConfig(decorated = false)) {
        awaitShown()
        val normal = normalPlacement()
        val size = windowState.sizePx
        enter(WindowPlacementMode.Maximized)
        requireWorkArea()
        returnToNormal(normal, size)
    }
    val state = harnessState(placementMode = WindowPlacementMode.Maximized)
    var firstFrame: IntSize? = null
    val result = harnessWindow(
        state = state,
        config = harnessConfig(decorated = false),
        onFramePresented = { if (firstFrame == null) firstFrame = state.sizePx },
    ) {
        awaitShown()
        requireWorkArea()
        check(firstFrame == IntSize(monitor.work.width, monitor.work.height)) { "First frame was $firstFrame" }
    }
    check(result.telemetry.syncResizeCount == 0L) { "Resized after the first frame" }
}

private fun offScreenPlacement() {
    windowsOnly()
    harnessWindow {
        awaitShown()
        windowState.restorePlacement(WindowPlacementSnapshot(50_000, 50_000, 600, 400, WindowPlacementMode.Normal))
        eventually("the window on a monitor with its size kept") {
            windowState.capturePlacement().let { it != null && it.x < 40_000 && it.y < 40_000 && it.width == 600 && it.height == 400 }
        }
        val sliver = WindowPlacementSnapshot(-615, -402, 620, 410, WindowPlacementMode.Normal)
        windowState.restorePlacement(sliver)
        eventually("a 5x8 px on-screen sliver to be kept in place") { windowState.capturePlacement() == sliver }
    }

    // Larger than the work area and saved on a monitor that is gone: default origin, size untouched.
    val monitor = Win32.primaryMonitor()
    val width = (monitor.work.width + 12).coerceAtMost(Win32.systemMetric(59 /* SM_CXMAXTRACK */))
    val height = (monitor.work.height + 24).coerceAtMost(Win32.systemMetric(60 /* SM_CYMAXTRACK */))
    val state = harnessState()
    state.restorePlacement(WindowPlacementSnapshot(50_000, 50_000, width, height, WindowPlacementMode.Normal))
    harnessWindow(state = state, config = harnessConfig(x = 96, y = 72)) {
        awaitShown()
        val expected = WindowPlacementSnapshot(
            x = 96 - (monitor.work.left - monitor.full.left),
            y = 72 - (monitor.work.top - monitor.full.top),
            width = width,
            height = height,
            mode = WindowPlacementMode.Normal,
        )
        check(windowState.capturePlacement() == expected) { "Expected $expected, got ${windowState.capturePlacement()}" }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun hideAndShow() {
    val color = mutableStateOf(PanelColor)
    harnessWindow(content = { Box(Modifier.fillMaxSize().background(color.value)) }) {
        awaitShown()
        val size = windowState.sizePx
        awaitPixels("the window") { if (it.composeMatchesClient()) null else "no Compose content" }
        repeat(2) { round ->
            windowState.isVisible = false
            eventually("hidden") { !windowState.isVisible }
            if (isWindows) {
                eventually("a hidden HWND") { !Win32.isVisible(nativeSurfaceHandle) }
            } else {
                eventually("the window to leave the screen") { !screenShowsWindow() }
            }
            val next = if (round == 0) Color.White else Color.Green
            awaitNewFrame("a frame after show") {
                color.value = next
                windowState.isVisible = true
            }
            if (isWindows) check(Win32.isVisible(nativeSurfaceHandle)) { "HWND not visible after show" }
            awaitPixels("current content after show #${round + 1}") {
                val pixel = it.rgb(it.width / 2, it.height / 2)
                val expected = if (round == 0) 0xFFFFFF else 0x00FF00
                if (pixel == expected && it.width == size.width && it.height == size.height) null
                else "#${pixel.toString(16)} at ${it.width}x${it.height}, expected #${expected.toString(16)} at $size"
            }
        }
    }
}

private fun rapidHideAndShow() {
    harnessWindow {
        awaitShown()
        repeat(5) {
            windowState.isVisible = false
            windowState.isVisible = true
            windowState.isVisible = false
            windowState.isVisible = true
            check(windowState.isVisible) { "Ended hidden" }
            awaitPixels("the window on screen") { if (it.composeMatchesClient()) null else "no Compose content" }
        }
    }
}

/**
 * A native key event arrives while the loop waits for a frame slot, unlike a hide from a coroutine. Drawing the
 * pending frame after it would break the hidden Wayland surface, so the next show would end the connection.
 */
@OptIn(UnsafeNativeHandleApi::class)
private fun hideFromInput() {
    val target = FocusTarget()
    val clock = mutableLongStateOf(0L)
    var hides = 0
    harnessWindow(content = {
        LaunchedEffect(Unit) { while (true) withFrameNanos { clock.longValue = it } }
        Box(
            target.modifier.fillMaxSize()
                .drawBehind { drawRect(if (clock.longValue / 100_000_000L % 2L == 0L) PanelColor else Color.DarkGray) }
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.H && windowState.isVisible) {
                        hides++
                        windowState.isVisible = false
                    }
                    true
                }
                .focusable(),
        )
    }) {
        awaitShown()
        repeat(3) { round ->
            target.focus()
            if (isWindows) Win32.postKeyTap(nativeSurfaceHandle, 0x48 /* H */) else wtype("h")
            eventually("key press #${round + 1} to hide the window") { hides == round + 1 && !windowState.isVisible }
            val presents = windowState.telemetry.composePresentCount
            staysTrue("no frames while hidden") { windowState.telemetry.composePresentCount == presents }
            awaitNewFrame("frames after show #${round + 1}") { windowState.isVisible = true }
        }
    }
}

private fun waylandMinimizeIsAdvisory() {
    if (isWindows) skip("Wayland only")
    val color = mutableStateOf(PanelColor)
    harnessWindow(content = { Box(Modifier.fillMaxSize().background(color.value)) }) {
        awaitShown()
        windowState.placementMode = WindowPlacementMode.Minimized
        awaitCommit("a bare commit while minimize is only requested") { requestCommit() }
        check(windowState.confirmedPlacementMode != WindowPlacementMode.Minimized) { "Wayland cannot confirm minimize" }
        windowState.placementMode = WindowPlacementMode.Normal
        windowState.bringToFront()
        awaitNewFrame("a frame after restoring") { color.value = Color.White }
        check(windowState.capturePlacement()?.mode == WindowPlacementMode.Normal) { "Still ${windowState.capturePlacement()}" }
    }
}

/** Runs a window without a driver, for cases where effects may never start. */
private fun bareWindow(
    state: DirectCompositionWindowState,
    onFramePresented: (FrameTelemetry) -> Unit,
    onReady: (DirectCompositionWindowScope) -> Unit,
    handler: DirectCompositionExceptionHandler = DirectCompositionExceptionHandler { throw AssertionError("Unexpected", it) },
    config: DirectCompositionConfig = harnessConfig(),
): DirectCompositionRunResult = runDirectCompositionWindow(
    state = state,
    config = config,
    exceptionHandler = handler,
    onFramePresented = onFramePresented,
    onReady = onReady,
) {
    Box(Modifier.fillMaxSize().background(PanelColor))
}

@OptIn(UnsafeNativeHandleApi::class)
private fun hideInFirstFrame() {
    for (closeToo in listOf(false, true)) {
        val state = harnessState(visible = false)
        var frames = 0
        var visibleAfterShow: Boolean? = null
        var osVisible = false
        bareWindow(
            state,
            onFramePresented = {
                frames++
                state.isVisible = false
                if (closeToo) state.close()
            },
            onReady = { scope ->
                state.isVisible = true
                visibleAfterShow = state.isVisible
                if (isWindows) osVisible = Win32.isVisible(scope.nativeSurfaceHandle)
                state.close()
            },
        ).requireClean()
        check(frames == 1 && visibleAfterShow == false && !osVisible) {
            "closeToo=$closeToo: frames=$frames visibleAfterShow=$visibleAfterShow osVisible=$osVisible"
        }
    }
}

private fun firstFrameFailure() {
    val boom = IllegalStateException("first frame")
    var ready = false
    val handled = mutableListOf<Throwable>()
    val thrown = runCatching {
        bareWindow(
            harnessState(),
            onFramePresented = { throw boom },
            onReady = { ready = true },
            handler = { handled += it },
        )
    }.exceptionOrNull()
    check(thrown === boom) { "Expected the callback's exception, got $thrown" }
    check(!ready) { "onReady ran after a failed start" }
    check(handled.isEmpty()) { "The startup exception also went to the handler: $handled" }
    // The process must be able to open the next window, with nothing leaked by the failed one.
    harnessWindow { awaitShown() }
}
