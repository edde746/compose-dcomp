package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.Win32PointerIcons
import dev.composedcomp.WindowSystemTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

internal val inputSuite = listOf(
    HarnessTest("sendKeyEvent reaches the focused element, only from the UI thread", body = ::syntheticKeys),
    HarnessTest("Escape goes to the focused element first, then dismisses", body = ::escapeDismisses),
    HarnessTest("a drag that leaves the window stays pressed", body = ::dragLeavesWindow),
    HarnessTest("typing, shortcuts and Alt combinations in a text field", body = ::win32Typing),
    HarnessTest("IME-processed keys are not delivered as key events", body = ::processKeyIsFiltered),
    HarnessTest("clicks, double clicks and wheel", body = ::win32Pointer),
    HarnessTest("frames go on while the title bar is held, and a double click maximizes", body = ::titleBarPress),
    HarnessTest("pointer icons set the exact system cursor", body = ::cursors),
    HarnessTest("a cancelled touch leaves no stuck contacts", body = ::touchCancel),
    HarnessTest("typing through the compositor", body = ::waylandTyping),
    HarnessTest("clicks through the compositor", body = ::waylandPointer),
    HarnessTest("OS theme and double-click settings reach Compose", body = ::osSettings),
)

/** Remembers where an element is, for injecting input at it. */
internal class Target {
    private var bounds = Rect.Zero
    val modifier: Modifier = Modifier.onGloballyPositioned { bounds = it.boundsInWindow() }
    val x: Int get() = bounds.center.x.roundToInt()
    val y: Int get() = bounds.center.y.roundToInt()
}

/** A focusable element whose focus can be requested and observed from the driver. */
internal class FocusTarget {
    private val requester = FocusRequester()
    private var focused = false
    val modifier: Modifier = Modifier.focusRequester(requester).onFocusChanged { focused = it.isFocused }

    suspend fun focus() {
        requester.requestFocus()
        eventually("the element to be focused") { focused }
    }
}

@OptIn(InternalComposeUiApi::class)
private fun syntheticKeys() {
    val target = FocusTarget()
    val seen = mutableListOf<KeyEventType>()
    harnessWindow(content = {
        Box(
            target.modifier.fillMaxSize().background(PanelColor)
                .onKeyEvent { event -> (event.key == Key.Back).also { if (it) seen += event.type } }
                .focusable(),
        )
    }) {
        awaitShown()
        target.focus()
        check(sendKeyEvent(KeyEvent(Key.Back, KeyEventType.KeyDown))) { "The key down was not consumed" }
        check(sendKeyEvent(KeyEvent(Key.Back, KeyEventType.KeyUp))) { "The key up was not consumed" }
        check(!sendKeyEvent(KeyEvent(Key.F5, KeyEventType.KeyDown))) { "An unhandled key was reported as consumed" }
        sendKeyEvent(KeyEvent(Key.F5, KeyEventType.KeyUp))
        val offThread = withContext(Dispatchers.Default) {
            runCatching { sendKeyEvent(KeyEvent(Key.Back, KeyEventType.KeyDown)) }
        }
        check(offThread.exceptionOrNull() is IllegalStateException) { "Off-thread call returned $offThread" }
        check(seen == listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) { "Delivered events: $seen" }
    }
}

@OptIn(InternalComposeUiApi::class, UnsafeNativeHandleApi::class)
private fun escapeDismisses() {
    val target = FocusTarget()
    val open = mutableStateOf(true)
    var consume = true
    harnessWindow(content = {
        Box(Modifier.fillMaxSize().background(PanelColor))
        if (open.value) {
            Popup(onDismissRequest = { open.value = false }, properties = PopupProperties(focusable = true)) {
                Box(target.modifier.size(120.dp).onKeyEvent { consume && it.key == Key.Escape }.focusable())
            }
        }
    }) {
        awaitShown()
        fun escape() {
            sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
            sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
        }
        target.focus()
        escape()
        staysTrue("a consumed Escape keeps the popup open") { open.value }
        consume = false
        escape()
        eventually("Escape to dismiss the popup") { !open.value }
        if (isWindows) {
            awaitNewFrame("the popup again") { open.value = true }
            target.focus()
            Win32.postKeyTap(nativeSurfaceHandle, 0x1B /* VK_ESCAPE */)
            eventually("a real Escape key to dismiss the popup") { !open.value }
        }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun dragLeavesWindow() {
    windowsOnly()
    val events = mutableListOf<Pair<PointerEventType, Boolean>>()
    harnessWindow(content = {
        Box(Modifier.fillMaxSize().background(PanelColor).pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent().let { events += it.type to it.buttons.isPrimaryPressed }
            }
        })
    }) {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        // Sent without a pause, so moves of the real mouse cannot come in between.
        Win32.sendMessage(hwnd, Win32.WM_MOUSEMOVE, 0L, Win32.makeLParam(200, 200))
        Win32.sendMessage(hwnd, Win32.WM_LBUTTONDOWN, 1L, Win32.makeLParam(200, 200))
        Win32.sendMessage(hwnd, Win32.WM_MOUSEMOVE, 1L, Win32.makeLParam(220, 200))
        Win32.sendMessage(hwnd, Win32.WM_MOUSELEAVE, 0L, 0L)
        Win32.sendMessage(hwnd, Win32.WM_MOUSEMOVE, 1L, Win32.makeLParam(240, 200))
        Win32.sendMessage(hwnd, Win32.WM_LBUTTONUP, 0L, Win32.makeLParam(240, 200))
        eventually("the release") { events.any { it.first == PointerEventType.Release } }
        val press = events.indexOfFirst { it.first == PointerEventType.Press }
        val release = events.indexOfFirst { it.first == PointerEventType.Release }
        check(events.count { it.first == PointerEventType.Press } == 1 && events.count { it.first == PointerEventType.Release } == 1) {
            "Expected one press and one release: $events"
        }
        check(press >= 0 && events.subList(press, release).all { it.second }) { "The button was released during the drag: $events" }
    }
}

private fun textFieldWindow(
    field: TextFieldState,
    target: FocusTarget,
    drive: suspend DirectCompositionWindowScope.() -> Unit,
) {
    harnessWindow(content = {
        Box(Modifier.fillMaxSize().background(Color.White).padding(40.dp)) {
            BasicTextField(state = field, modifier = target.modifier.fillMaxWidth())
        }
    }) {
        awaitShown()
        target.focus()
        drive()
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun win32Typing() {
    windowsOnly()
    val field = TextFieldState()
    textFieldWindow(field, FocusTarget()) {
        val hwnd = nativeSurfaceHandle
        Win32.postText(hwnd, "ZeroAWT!X")
        Win32.postKeyTap(hwnd, 0x08 /* VK_BACK */)
        // Alt+F produces WM_SYSCHAR; it must not type an 'f' before the '?' that follows.
        Win32.postMessage(hwnd, Win32.WM_SYSCHAR, 'f'.code.toLong(), 0x20000001L)
        Win32.postText(hwnd, "?")
        eventually("typed text ending in '?'") { field.text.endsWith("?") }
        check(field.text.toString() == "ZeroAWT!?") { "Text is '${field.text}'" }

        setClipboardText("stale")
        Win32.sendCtrlKey(hwnd, 0x41 /* A */)
        Win32.sendCtrlKey(hwnd, 0x43 /* C */)
        eventually("Ctrl+A, Ctrl+C to copy the text") { getClipboardText() == "ZeroAWT!?" }

        setClipboardText("Pasted")
        Win32.sendCtrlKey(hwnd, 0x41)
        Win32.sendCtrlKey(hwnd, 0x56 /* V */)
        eventually("Ctrl+A, Ctrl+V to replace the text") { field.text.toString() == "Pasted" }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun processKeyIsFiltered() {
    windowsOnly()
    val target = FocusTarget()
    val downs = mutableListOf<Pair<Key, Int>>()
    harnessWindow(content = {
        Box(
            target.modifier.fillMaxSize().background(PanelColor)
                .onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown) downs += it.key to it.utf16CodePoint
                    false
                }
                .focusable(),
        )
    }) {
        awaitShown()
        target.focus()
        Win32.postKeyTap(nativeSurfaceHandle, 0xE5 /* VK_PROCESSKEY */)
        Win32.postKeyTap(nativeSurfaceHandle, 'A'.code)
        eventually("the A key") { downs.any { it.first == Key.A } }
        check(downs.size == 1 && downs.single().second.toChar().lowercaseChar() == 'a') { "Key downs: $downs" }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun win32Pointer() {
    windowsOnly()
    val button = Target()
    val list = Target()
    val listState = LazyListState()
    var clicks = 0
    harnessWindow(content = {
        Column(Modifier.fillMaxSize().background(PanelColor).padding(24.dp)) {
            Box(button.modifier.size(160.dp, 48.dp).background(Color.White).clickable { clicks++ })
            LazyColumn(list.modifier.fillMaxSize(), state = listState) {
                items(80) { i -> Box(Modifier.fillMaxWidth().height(36.dp).background(if (i % 2 == 0) Color.Gray else Color.DarkGray)) }
            }
        }
    }) {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        Win32.postClick(hwnd, button.x, button.y)
        eventually("one click") { clicks == 1 }
        // The second press of an OS double click must arrive as a press of its own.
        Win32.postClick(hwnd, button.x, button.y)
        Win32.postClick(hwnd, button.x, button.y)
        eventually("both clicks of a double click") { clicks == 3 }

        val client = getClientRectScreenPx()
        repeat(6) { Win32.postWheel(hwnd, client[0] + list.x, client[1] + list.y, -120) }
        eventually("the list to scroll") { listState.firstVisibleItemIndex >= 1 }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun titleBarPress() {
    windowsOnly()
    val clock = mutableLongStateOf(0L)
    harnessWindow(
        state = DirectCompositionWindowState(initialTitle = "compose-dcomp harness", initialAlwaysOnTop = true),
        content = {
            LaunchedEffect(Unit) { while (true) withFrameNanos { clock.longValue = it } }
            Box(
                Modifier.fillMaxSize()
                    .drawBehind { drawRect(if (clock.longValue / 100_000_000L % 2L == 0L) PanelColor else Color.DarkGray) },
            )
        },
    ) {
        awaitShown()
        windowState.bringToFront()
        val hwnd = nativeSurfaceHandle
        val client = getClientRectScreenPx()
        val x = (client[0] + client[2]) / 2
        val y = (Win32.windowRect(hwnd).top + client[1]) / 2
        val rect = Win32.windowRect(hwnd)
        val frames = CopyOnWriteArrayList<Long>()
        // Off the UI thread, which is what the press may block.
        withContext(Dispatchers.IO) {
            val originalCursor = Win32.cursorPos()
            try {
                Thread.sleep(600L)
                Win32.setCursorPos(x, y)
                Thread.sleep(40L)
                check(Win32.windowAt(x, y) == hwnd) { "Another window covers the harness window's title bar" }
                addOnFramePresentedListener { frames += System.nanoTime() }.use {
                    frames += System.nanoTime()
                    Win32.sendMouse(Win32.MOUSE_LEFT_DOWN)
                    try {
                        Thread.sleep(400L)
                    } finally {
                        Win32.sendMouse(Win32.MOUSE_LEFT_UP)
                    }
                    frames += System.nanoTime()
                }
                val longest = frames.sorted().zipWithNext { a, b -> b - a }.max() / 1_000_000L
                println("  ${frames.size - 2} frames in 400 ms, longest gap $longest ms")
                check(longest < 250L) { "No frame for $longest ms while the title bar was held" }
                check(Win32.windowRect(hwnd) == rect) { "The window moved from $rect to ${Win32.windowRect(hwnd)}" }

                Thread.sleep(windowState.doubleClickTimeoutMillis + 100L)
                repeat(2) {
                    Win32.sendLeftClick()
                    Thread.sleep(60L)
                }
                eventually("a double click on the title bar to maximize") { Win32.isZoomed(hwnd) }
            } finally {
                Win32.setCursorPos(originalCursor.first, originalCursor.second)
            }
        }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun cursors() {
    windowsOnly()
    val expected = listOf(
        PointerIcon.Hand to Win32.systemCursor(Win32.IDC_HAND),
        Win32PointerIcons.ResizeHorizontal to Win32.systemCursor(Win32.IDC_SIZEWE),
        Win32PointerIcons.None to 0L,
        PointerIcon.Hand to Win32.systemCursor(Win32.IDC_HAND),
    )
    val targets = expected.map { Target() }
    harnessWindow(content = {
        Column(Modifier.fillMaxSize().background(PanelColor).padding(24.dp)) {
            expected.forEachIndexed { i, (icon, _) ->
                Box(targets[i].modifier.fillMaxWidth().height(60.dp).pointerHoverIcon(icon))
            }
        }
    }) {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        expected.forEachIndexed { i, (icon, handle) ->
            var actual = -1L
            val matched = runCatching {
                eventually("cursor") {
                    actual = Win32.cursorAt(hwnd, targets[i].x, targets[i].y)
                    actual == handle
                }
            }
            check(matched.isSuccess) { "Target $i ($icon) shows cursor $actual instead of $handle" }
        }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun touchCancel() {
    windowsOnly()
    var pressed = 0
    var mostPressed = 0
    harnessWindow(content = {
        Box(Modifier.fillMaxSize().background(PanelColor).pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    // Windows turns touches that land on some windows into mouse input; those are not contacts.
                    pressed = awaitPointerEvent().changes.count { it.pressed && it.type == PointerType.Touch }
                    mostPressed = maxOf(mostPressed, pressed)
                }
            }
        })
    }) {
        awaitShown()
        windowState.alwaysOnTop = true
        windowState.bringToFront()
        val client = getClientRectScreenPx()
        // Until the window is really in front, a finger would land on whatever still covers it.
        eventually("the window to be in front") {
            windowState.isFocused &&
                (1..2).all { Win32.windowAt(client[0] + 200 * it, client[1] + 200) == nativeSurfaceHandle }
        }
        var travel = 0
        // One frame: the flags of the first finger and, 200 px to its right, of the second one.
        suspend fun tryInject(vararg flags: Int): Int = Win32.injectTouch(
            flags.mapIndexed { i, flag -> Win32.Contact(flag, client[0] + 200 * (i + 1) + travel, client[1] + 200) }
        )
        suspend fun inject(frame: String, vararg flags: Int) {
            val error = tryInject(*flags)
            check(error == 0) { "Touch $frame rejected with Windows error $error" }
        }
        // Windows ends injected contacts that are not refreshed, so keep moving them.
        suspend fun holdUntil(what: String, contacts: Int, condition: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!condition()) {
                // Losing the focus cancels the gesture, so a focus change on a live desktop ends up here too.
                check(System.nanoTime() < deadline) {
                    "Timed out waiting for $what; $pressed contacts are down, window focused=${windowState.isFocused}"
                }
                travel++
                inject("update", *IntArray(contacts) { Win32.TOUCH_UPDATE })
                delay(10L)
            }
        }
        if (!Win32.initializeTouch(maxContacts = 2)) skip("this session does not support touch injection")
        val denied = tryInject(Win32.TOUCH_DOWN)
        if (denied == 5 /* ERROR_ACCESS_DENIED */) skip("this session denies touch injection")
        check(denied == 0) { "Touch down rejected with Windows error $denied" }
        // One finger at a time: Windows delivers nothing for two that land in the same frame and rest, until they lift.
        // Rarely, Windows still sends the first finger to another window and only its moves here, as mouse input.
        repeat(2) { attempt ->
            val giveUp = System.nanoTime() + 1_000_000_000L
            holdUntil("the first touch contact", contacts = 1) { pressed == 1 || System.nanoTime() > giveUp }
            if (pressed == 0) {
                println("  touch ${attempt + 1} did not reach the window; lifting the finger and trying again")
                inject("up", Win32.TOUCH_UP)
                inject("down", Win32.TOUCH_DOWN)
            }
        }
        holdUntil("the first touch contact", contacts = 1) { pressed == 1 }
        inject("second down", Win32.TOUCH_UPDATE, Win32.TOUCH_DOWN)
        holdUntil("two touch contacts", contacts = 2) { pressed == 2 }
        inject("cancel", Win32.TOUCH_CANCEL, Win32.TOUCH_CANCEL)
        eventually("the cancelled contacts to go away") { pressed == 0 }

        mostPressed = 0
        inject("down", Win32.TOUCH_DOWN)
        holdUntil("the next touch", contacts = 1) { pressed >= 1 }
        inject("up", Win32.TOUCH_UP)
        eventually("the touch to end") { pressed == 0 }
        check(mostPressed == 1) { "A single touch after the cancel was reported as $mostPressed contacts" }
    }
}

/**
 * Sends keys through a virtual keyboard. The keyboard exists only while the tool runs, so it waits for the window to
 * bind it before typing and stays until the keys are delivered.
 */
internal suspend fun wtype(vararg args: String) {
    if (!Compositor.hasTool("wtype")) skip("wtype is not installed")
    val ok = withContext(Dispatchers.IO) { Compositor.runs(listOf("wtype", "-s", "400", *args, "-s", "200")) }
    if (!ok) skip("the compositor does not support virtual keyboards")
}

private fun waylandTyping() {
    if (isWindows) skip("Wayland only")
    val field = TextFieldState()
    textFieldWindow(field, FocusTarget()) {
        wtype("Zero-AWT é")
        eventually("text typed through the compositor") { field.text.toString() == "Zero-AWT é" }
        wtype("-M", "ctrl", "-k", "a", "-m", "ctrl", "-k", "BackSpace")
        eventually("Ctrl+A, Backspace to clear the text") { field.text.isEmpty() }
    }
}

/** Gives sway's seat a pointer until closed: a headless session has none, and then clients get no pointer events. */
private class VirtualPointer : AutoCloseable {
    private val socket = SocketChannel.open(
        UnixDomainSocketAddress.of(Path.of(System.getenv("XDG_RUNTIME_DIR")).resolve(System.getenv("WAYLAND_DISPLAY"))),
    )

    init {
        request(DISPLAY, 1) { putInt(REGISTRY) } // get_registry
        val name = checkNotNull(managerName()) { "Sway does not offer $MANAGER_INTERFACE" }
        request(REGISTRY, 0) { // bind
            putInt(name)
            putInt(MANAGER_INTERFACE.length + 1)
            put(MANAGER_INTERFACE.toByteArray())
            repeat(4 - MANAGER_INTERFACE.length % 4) { put(0) }
            putInt(1)
            putInt(MANAGER)
        }
        request(MANAGER, 0) { putInt(0).putInt(POINTER) } // create_virtual_pointer on the default seat
    }

    /** Reads the registry up to the answer to a sync, which follows the last global. */
    private fun managerName(): Int? {
        request(DISPLAY, 0) { putInt(SYNC) }
        var found: Int? = null
        while (true) {
            val header = read(8)
            val sender = header.getInt()
            val sizeAndOpcode = header.getInt()
            val body = read((sizeAndOpcode ushr 16) - 8)
            if (sender == SYNC) return found
            if (sender != REGISTRY || sizeAndOpcode and 0xFFFF != 0) continue
            val name = body.getInt()
            val chars = ByteArray(body.getInt() - 1).also { body.get(it) }
            if (String(chars) == MANAGER_INTERFACE) found = name
        }
    }

    private fun read(size: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder())
        while (buffer.hasRemaining()) check(socket.read(buffer) >= 0) { "Sway closed the virtual pointer's connection" }
        return buffer.flip()
    }

    private fun request(target: Int, opcode: Int, arguments: ByteBuffer.() -> Unit) {
        val buffer = ByteBuffer.allocate(128).order(ByteOrder.nativeOrder()).position(8)
        buffer.arguments()
        buffer.putInt(0, target).putInt(4, (buffer.position() shl 16) or opcode).flip()
        while (buffer.hasRemaining()) socket.write(buffer)
    }

    override fun close() = socket.close()

    private companion object {
        const val MANAGER_INTERFACE = "zwlr_virtual_pointer_manager_v1"
        const val DISPLAY = 1
        const val REGISTRY = 2
        const val SYNC = 3
        const val MANAGER = 4
        const val POINTER = 5
    }
}

private fun waylandPointer() {
    if (isWindows) skip("Wayland only")
    if (!Compositor.isSway) skip("only sway can inject pointer input")
    if (Compositor.seatHasPointer()) clickThroughSway() else VirtualPointer().use { clickThroughSway() }
}

private fun clickThroughSway() {
    val button = Target()
    var hovered = false
    var clicks = 0
    harnessWindow(content = {
        Box(Modifier.fillMaxSize().background(PanelColor).padding(60.dp)) {
            Box(
                button.modifier.size(160.dp, 60.dp).background(Color.White).clickable { clicks++ }.pointerInput(Unit) {
                    awaitPointerEventScope { while (true) hovered = awaitPointerEvent().type != PointerEventType.Exit }
                },
            )
        }
    }) {
        awaitShown()
        val (left, top) = Compositor.windowPosition()
        val x = left + (button.x / windowState.dpiScale).roundToInt()
        val y = top + (button.y / windowState.dpiScale).roundToInt()
        // Sway reports the final position before it has moved a new window there.
        eventually("the pointer to reach the button") {
            Compositor.swaymsg("seat - cursor set $x $y")
            hovered
        }
        repeat(2) {
            Compositor.swaymsg("seat - cursor press button1")
            delay(20L)
            Compositor.swaymsg("seat - cursor release button1")
        }
        eventually("two clicks through the compositor") { clicks == 2 }
    }
}

private fun registryTheme(name: String): WindowSystemTheme {
    val value = Win32Registry.read("""Software\Microsoft\Windows\CurrentVersion\Themes\Personalize""", name)
    return when (value?.takeIf { it.isDword }?.dword) {
        null -> WindowSystemTheme.Unknown
        0 -> WindowSystemTheme.Dark
        else -> WindowSystemTheme.Light
    }
}

private fun osSettings() {
    var problem: String? = "not composed"
    harnessWindow(content = {
        val dark = isSystemInDarkTheme()
        val doubleTap = LocalViewConfiguration.current.doubleTapTimeoutMillis
        SideEffect {
            problem = when {
                dark != (windowState.systemTheme == WindowSystemTheme.Dark) -> "isSystemInDarkTheme=$dark, OS ${windowState.systemTheme}"
                doubleTap != windowState.doubleClickTimeoutMillis -> "doubleTapTimeout=$doubleTap, OS ${windowState.doubleClickTimeoutMillis}"
                doubleTap !in 100L..2_000L -> "implausible double-click time $doubleTap"
                windowState.doubleClickSizePx.width <= 0 || windowState.doubleClickSizePx.height <= 0 ->
                    "double-click size ${windowState.doubleClickSizePx}"
                isWindows && windowState.systemTheme != registryTheme("AppsUseLightTheme") ->
                    "systemTheme ${windowState.systemTheme}, the apps' setting is ${registryTheme("AppsUseLightTheme")}"
                isWindows && windowState.shellTheme != registryTheme("SystemUsesLightTheme") ->
                    "shellTheme ${windowState.shellTheme}, the shell's setting is ${registryTheme("SystemUsesLightTheme")}"
                !isWindows && windowState.shellTheme != windowState.systemTheme ->
                    "shellTheme ${windowState.shellTheme} differs from systemTheme ${windowState.systemTheme}"
                else -> null
            }
        }
        Box(Modifier.fillMaxSize().background(PanelColor))
    }) {
        awaitShown()
        check(problem == null) { "$problem" }
    }
}
