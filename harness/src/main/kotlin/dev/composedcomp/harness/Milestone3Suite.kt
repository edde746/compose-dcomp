package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.composedcomp.ClientSideWindowFrame
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.FrameTelemetry
import dev.composedcomp.NativeUnderlayPlane
import dev.composedcomp.SyntheticUnderlaySurface
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.Win32PointerIcons
import dev.composedcomp.WindowIconSize
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.WindowPlacementSnapshot
import dev.composedcomp.WindowSystemTheme
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

@OptIn(UnsafeNativeHandleApi::class)
internal fun runMilestone3Suite() {
    runM3DesktopFeaturesHardening()
    runM3ExceptionHandlerResilience()
    runM3MultiThreadedRectManagerStress()
    runM3WarpSoftwareFallback()
    runM3InteractiveNoDesktopModuleProof()
    runM3PlezyFeaturesVerification()
}

@OptIn(UnsafeNativeHandleApi::class)
internal fun runM3DesktopFeaturesHardening() {
    println("[M3-1] Testing desktop input, double-click, WM_SYSCHAR rejection, Dispatchers.Main, TextField/shortcuts, wheel scroll, real Win32 cursors, clipboard, WM_DPICHANGED, and real Win32 window states...")
    val uiThreadId = Thread.currentThread().threadId()
    val winState = DirectCompositionWindowState(
        initialTitle = "compose-dcomp M3 Desktop Features",
        initialDarkTitleBar = true,
    )

    val textFieldRectRef = AtomicReference<Rect?>(null)
    val handBoxRectRef = AtomicReference<Rect?>(null)
    val resizeCursorBoxRectRef = AtomicReference<Rect?>(null)
    val doubleClickBtnRectRef = AtomicReference<Rect?>(null)
    val listRectRef = AtomicReference<Rect?>(null)

    val typedResultRef = AtomicReference("")
    val copiedClipboardRef = AtomicReference<String?>(null)
    val pastedResultRef = AtomicReference("")
    val wheelScrolledIndexRef = AtomicInteger(0)
    val doubleClickCountRef = AtomicInteger(0)
    val clipboardRoundTripOk = AtomicBoolean(false)
    val dispatchersMainOk = AtomicBoolean(false)
    val topmostOk = AtomicBoolean(false)
    val placementLifecycleOk = AtomicBoolean(false)
    val minMaxClampOk = AtomicBoolean(false)
    val cursorHandExactOk = AtomicBoolean(false)
    val cursorResizeExactOk = AtomicBoolean(false)
    val titleWin32Ok = AtomicBoolean(false)
    val iconWin32Ok = AtomicBoolean(false)
    val iconChurnGrowth = AtomicReference<Pair<Int, Int>?>(null)
    val lastIcons = AtomicReference<Pair<Long, Long>?>(null)
    val darkTitleBarWin32Ok = AtomicBoolean(false)
    val dpiChangedOk = AtomicBoolean(false)

    val runRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 920,
            heightDp = 620,
            x = 80,
            y = 80,
            darkTitleBar = true,
            enableDebugLayer = true,
            vsync = true,
        ),
        onCloseRequest = { winState.close() },
    ) {
        val textFieldState = rememberTextFieldState("")
        val listState = rememberLazyListState()

        LaunchedEffect(Unit) {
            try {
                Win32TestBridge.setForeground(hwnd)
                delay(180L)

                // 0. Verify Dispatchers.Main resolves cleanly to our Win32 UI thread with ZERO AWT!
                val mainThreadId = withContext(Dispatchers.Default) {
                    withContext(Dispatchers.Main) {
                        Thread.currentThread().threadId()
                    }
                }
                dispatchersMainOk.set(mainThreadId == uiThreadId)

                // 1. UTF-16 Clipboard round-trip (including non-BMP emoji surrogate pair + CJK + accents)
                val probeText = "compose-dcomp \uD83D\uDE80 café 日本語 123"
                setClipboardText(probeText)
                val gotClip = getClipboardText()
                clipboardRoundTripOk.set(gotClip == probeText)

                // 2. Focus BasicTextField, type via WM_CHAR, verify VK_BACK, verify WM_SYSCHAR (Alt+F) is NOT typed!
                val tfRect = textFieldRectRef.get()
                if (tfRect != null) {
                    val tx = ((tfRect.left + tfRect.right) * 0.5f).roundToInt()
                    val ty = ((tfRect.top + tfRect.bottom) * 0.5f).roundToInt()
                    Win32TestBridge.postClick(hwnd, tx, ty)
                    delay(120L)
                    Win32TestBridge.postTypedText(hwnd, "ZeroAWT!X")
                    Win32TestBridge.postKeyTap(hwnd, 0x08 /* VK_BACK */)
                    // Alt+F generates WM_SYSCHAR('f') — must NOT insert 'f' into BasicTextField!
                    Win32TestBridge.postMessage(hwnd, Win32TestBridge.WM_SYSCHAR, 'f'.code.toLong(), 0x20000001L)
                    delay(150L)
                    typedResultRef.set(textFieldState.text.toString())

                    // Ctrl+A + Ctrl+C shortcut -> verify Win32 clipboard gets "ZeroAWT!"
                    setClipboardText("stale")
                    Win32TestBridge.sendKeyWithCtrl(hwnd, 0x41 /* A */)
                    delay(60L)
                    Win32TestBridge.sendKeyWithCtrl(hwnd, 0x43 /* C */)
                    delay(100L)
                    copiedClipboardRef.set(getClipboardText())

                    // Ctrl+A + Ctrl+V paste into BasicTextField
                    setClipboardText("PastedViaWin32")
                    Win32TestBridge.sendKeyWithCtrl(hwnd, 0x41 /* A */)
                    delay(60L)
                    Win32TestBridge.sendKeyWithCtrl(hwnd, 0x56 /* V */)
                    delay(120L)
                    pastedResultRef.set(textFieldState.text.toString())
                }

                // 3. Rapid double-click test (proving CS_DBLCLKS bug is fixed: BOTH presses reach Compose!)
                doubleClickBtnRectRef.get()?.let { r ->
                    val bx = ((r.left + r.right) * 0.5f).roundToInt()
                    val by = ((r.top + r.bottom) * 0.5f).roundToInt()
                    Win32TestBridge.postClick(hwnd, bx, by)
                    Win32TestBridge.postClick(hwnd, bx, by)
                    delay(120L)
                }

                // 4. Hover over PointerIcon.Hand & Win32PointerIcons.ResizeHorizontal -> verify EXACT HCURSOR handle match!
                // The real cursor goes there too: the first WM_MOUSEMOVE tracks the mouse's leaving (TME_LEAVE), and
                // with the real cursor elsewhere Windows answers WM_MOUSELEAVE at once, which resets the pointer icon.
                val expectedHand = Win32TestBridge.loadSystemCursor(Win32TestBridge.IDC_HAND)
                val expectedSizeWe = Win32TestBridge.loadSystemCursor(Win32TestBridge.IDC_SIZEWE)
                val hoverOrigin = getClientRectScreenPx()
                handBoxRectRef.get()?.let { r ->
                    val hx = ((r.left + r.right) * 0.5f).roundToInt()
                    val hy = ((r.top + r.bottom) * 0.5f).roundToInt()
                    Win32Input.setCursorPos(hoverOrigin[0] + hx, hoverOrigin[1] + hy)
                    Win32TestBridge.postMessage(hwnd, Win32TestBridge.WM_MOUSEMOVE, 0L, Win32TestBridge.makeLParam(hx, hy))
                    delay(80L)
                    // Also trigger WM_SETCURSOR(HTCLIENT=1) as Win32 does when pointer moves in client area
                    Win32TestBridge.sendMessage(hwnd, 0x0020 /* WM_SETCURSOR */, hwnd, 0x02000001L)
                    cursorHandExactOk.set(Win32TestBridge.getCurrentCursorHandle() == expectedHand)
                }
                resizeCursorBoxRectRef.get()?.let { r ->
                    val rx = ((r.left + r.right) * 0.5f).roundToInt()
                    val ry = ((r.top + r.bottom) * 0.5f).roundToInt()
                    Win32Input.setCursorPos(hoverOrigin[0] + rx, hoverOrigin[1] + ry)
                    Win32TestBridge.postMessage(hwnd, Win32TestBridge.WM_MOUSEMOVE, 0L, Win32TestBridge.makeLParam(rx, ry))
                    delay(80L)
                    Win32TestBridge.sendMessage(hwnd, 0x0020 /* WM_SETCURSOR */, hwnd, 0x02000001L)
                    cursorResizeExactOk.set(Win32TestBridge.getCurrentCursorHandle() == expectedSizeWe)
                }

                // 5. Mouse wheel scrolling in LazyColumn
                listRectRef.get()?.let { lRect ->
                    val clientScreen = getClientRectScreenPx()
                    val sx = clientScreen[0] + ((lRect.left + lRect.right) * 0.5f).roundToInt()
                    val sy = clientScreen[1] + ((lRect.top + lRect.bottom) * 0.5f).roundToInt()
                    repeat(6) {
                        Win32TestBridge.postWheel(hwnd, sx, sy, -120)
                        delay(20L)
                    }
                    delay(180L)
                    wheelScrolledIndexRef.set(listState.firstVisibleItemIndex)
                }

                // 6. Real Win32 truth verification for icon, title, darkTitleBar, alwaysOnTop, min/max clamp, WM_DPICHANGED & placement
                val iconBytes = ByteArray(32 * 32 * 4)
                for (i in 0 until 32 * 32) {
                    iconBytes[i * 4] = 0xF7.toByte()
                    iconBytes[i * 4 + 1] = 0xC3.toByte()
                    iconBytes[i * 4 + 2] = 0x4F.toByte()
                    iconBytes[i * 4 + 3] = 0xFF.toByte()
                }
                windowState.setIconBgra(iconBytes, 32, 32)
                windowState.title = "compose-dcomp M3 Updated Title"
                windowState.darkTitleBar = false
                windowState.darkTitleBar = true
                delay(40L)
                val bothBig = Win32TestBridge.getWindowIcon(hwnd, big = true)
                val bothSmall = Win32TestBridge.getWindowIcon(hwnd, big = false)
                // Then each icon on its own: the small one replaced leaves the big one as it was, and the other way.
                windowState.setIconBgra(ByteArray(16 * 16 * 4) { if (it % 4 == 3) 0xFF.toByte() else 0x40.toByte() }, 16, 16, WindowIconSize.Small)
                delay(40L)
                val smallOnlySmall = Win32TestBridge.getWindowIcon(hwnd, big = false)
                val smallOnlyBig = Win32TestBridge.getWindowIcon(hwnd, big = true)
                windowState.setIconBgra(iconBytes, 32, 32, WindowIconSize.Big)
                delay(40L)
                val bigOnlyBig = Win32TestBridge.getWindowIcon(hwnd, big = true)
                val bigOnlySmall = Win32TestBridge.getWindowIcon(hwnd, big = false)
                iconWin32Ok.set(
                    bothBig != 0L && bothSmall != 0L && bothBig != bothSmall &&
                        smallOnlySmall != 0L && smallOnlySmall != bothSmall && smallOnlyBig == bothBig &&
                        bigOnlyBig != 0L && bigOnlyBig != bothBig && bigOnlySmall == smallOnlySmall,
                )
                // Replacing the icons frees the ones replaced: 40 rounds of Both, Small and Big leave the process's
                // USER objects (the HICONs) and GDI objects (their bitmaps) where they were.
                val userBeforeChurn = Win32TestBridge.guiObjects(user = true)
                val gdiBeforeChurn = Win32TestBridge.guiObjects(user = false)
                val smallBytes = ByteArray(16 * 16 * 4) { if (it % 4 == 3) 0xFF.toByte() else 0x80.toByte() }
                repeat(40) {
                    windowState.setIconBgra(iconBytes, 32, 32)
                    windowState.setIconBgra(smallBytes, 16, 16, WindowIconSize.Small)
                    windowState.setIconBgra(iconBytes, 32, 32, WindowIconSize.Big)
                    delay(5L)
                }
                delay(80L)
                iconChurnGrowth.set(
                    (Win32TestBridge.guiObjects(user = true) - userBeforeChurn) to (Win32TestBridge.guiObjects(user = false) - gdiBeforeChurn),
                )
                // The window's last two icons, which its teardown destroys.
                val lastBig = Win32TestBridge.getWindowIcon(hwnd, big = true)
                val lastSmall = Win32TestBridge.getWindowIcon(hwnd, big = false)
                if (Win32TestBridge.isIconAlive(lastBig) && Win32TestBridge.isIconAlive(lastSmall)) lastIcons.set(lastBig to lastSmall)
                titleWin32Ok.set(Win32TestBridge.getWindowText(hwnd) == "compose-dcomp M3 Updated Title")
                darkTitleBarWin32Ok.set(Win32TestBridge.isDarkTitleBarEnabled(hwnd))

                // alwaysOnTop -> verify real WS_EX_TOPMOST bit toggled on and off
                windowState.alwaysOnTop = true
                delay(40L)
                val exOn = Win32TestBridge.getWindowExStyle(hwnd)
                windowState.alwaysOnTop = false
                delay(40L)
                val exOff = Win32TestBridge.getWindowExStyle(hwnd)
                topmostOk.set(((exOn and Win32TestBridge.WS_EX_TOPMOST) != 0L) && ((exOff and Win32TestBridge.WS_EX_TOPMOST) == 0L))

                // Real min & max clamping check BEFORE restoring placement!
                val savedPlacement = windowState.capturePlacement()
                windowState.setMinMaxSizePx(minWidthPx = 440, minHeightPx = 320, maxWidthPx = 1200, maxHeightPx = 820)
                windowState.setClientBoundsPx(widthPx = 200, heightPx = 150)
                delay(60L)
                val minClamped = windowState.sizePx.width >= 440 && windowState.sizePx.height >= 320
                windowState.setClientBoundsPx(widthPx = 1500, heightPx = 1000)
                delay(60L)
                val maxClamped = windowState.sizePx.width <= 1200 && windowState.sizePx.height <= 820
                minMaxClampOk.set(minClamped && maxClamped)

                // Clear max limit before testing Maximized / Fullscreen
                windowState.setMinMaxSizePx(minWidthPx = 0, minHeightPx = 0, maxWidthPx = 0, maxHeightPx = 0)
                windowState.restorePlacement(savedPlacement)
                delay(80L)

                // WM_DPICHANGED verification (simulate moving to 150% DPI = 144 DPI monitor, then back)
                val origDpi = windowState.dpiScale
                Win32TestBridge.sendDpiChanged(hwnd, 144, 80, 80, 1000, 700)
                delay(60L)
                val saw150 = kotlin.math.abs(windowState.dpiScale - 1.5f) < 0.01f
                Win32TestBridge.sendDpiChanged(hwnd, (origDpi * 96f).roundToInt(), 80, 80, 1000, 700)
                delay(60L)
                dpiChangedOk.set(saw150)

                windowState.restorePlacement(savedPlacement)
                delay(80L)

                // Placement lifecycle verified against REAL Win32 HWND flags (IsZoomed, WS_CAPTION, IsIconic)
                val normalW = windowState.sizePx.width
                windowState.placementMode = WindowPlacementMode.Maximized
                delay(120L)
                val sawMax = Win32TestBridge.isZoomed(hwnd) && windowState.sizePx.width > normalW

                windowState.placementMode = WindowPlacementMode.Fullscreen
                delay(120L)
                val sawFs = (Win32TestBridge.getWindowStyle(hwnd) and Win32TestBridge.WS_CAPTION) == 0L

                windowState.placementMode = WindowPlacementMode.Minimized
                delay(120L)
                val sawMin = Win32TestBridge.isIconic(hwnd)

                windowState.restorePlacement(savedPlacement)
                delay(140L)
                val sawRestored = !Win32TestBridge.isIconic(hwnd) &&
                    !Win32TestBridge.isZoomed(hwnd) &&
                    (Win32TestBridge.getWindowStyle(hwnd) and Win32TestBridge.WS_CAPTION) == Win32TestBridge.WS_CAPTION &&
                    kotlin.math.abs(windowState.sizePx.width - normalW) <= 4
                placementLifecycleOk.set(sawMax && sawFs && sawMin && sawRestored)
            } finally {
                windowState.close()
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF141B29))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BasicText(
                text = "Milestone 3 Desktop Hardening Suite",
                style = TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold),
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF0C101B))
                    .border(1.dp, Color(0xFF4FC3F7), RoundedCornerShape(8.dp))
                    .onGloballyPositioned { textFieldRectRef.set(it.boundsInWindow()) }
                    .padding(12.dp)
            ) {
                BasicTextField(
                    state = textFieldState,
                    textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
                    cursorBrush = SolidColor(Color(0xFF4FC3F7)),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF26A69A))
                        .pointerHoverIcon(PointerIcon.Hand)
                        .onGloballyPositioned { handBoxRectRef.set(it.boundsInWindow()) }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    BasicText("Hand Cursor Target", style = TextStyle(color = Color.White, fontSize = 14.sp))
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF5C6BC0))
                        .pointerHoverIcon(Win32PointerIcons.ResizeHorizontal)
                        .onGloballyPositioned { resizeCursorBoxRectRef.set(it.boundsInWindow()) }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    BasicText("Resize Cursor Target", style = TextStyle(color = Color.White, fontSize = 14.sp))
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF7C4DFF))
                        .clickable { doubleClickCountRef.incrementAndGet() }
                        .onGloballyPositioned { doubleClickBtnRectRef.set(it.boundsInWindow()) }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    BasicText("Double-Click Target", style = TextStyle(color = Color.White, fontSize = 14.sp))
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF0E1422))
                    .onGloballyPositioned { listRectRef.set(it.boundsInWindow()) }
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(80) { idx ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .background(if (idx % 2 == 0) Color(0xFF1A2438) else Color(0xFF202D45))
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        BasicText("Scrollable Row #$idx", style = TextStyle(color = Color.White, fontSize = 13.sp))
                    }
                }
            }
        }
    }

    val iconsAfterTeardown = lastIcons.get()?.let { (big, small) -> Win32TestBridge.isIconAlive(big) to Win32TestBridge.isIconAlive(small) }
    println(
        "  iconChurn(120 replacements) userObjects=+${iconChurnGrowth.get()?.first} gdiObjects=+${iconChurnGrowth.get()?.second}; " +
            "last icons alive after the window's teardown (big, small)=$iconsAfterTeardown",
    )
    println(
        "  dispatchersMain=${dispatchersMainOk.get()} clipboard=${clipboardRoundTripOk.get()} " +
            "typed=\"${typedResultRef.get()}\" ctrlC=\"${copiedClipboardRef.get()}\" ctrlV=\"${pastedResultRef.get()}\" " +
            "dblClicks=${doubleClickCountRef.get()} wheelIdx=${wheelScrolledIndexRef.get()} " +
            "handCur=${cursorHandExactOk.get()} resizeCur=${cursorResizeExactOk.get()} " +
            "title=${titleWin32Ok.get()} icon=${iconWin32Ok.get()} darkBar=${darkTitleBarWin32Ok.get()} " +
            "topmost=${topmostOk.get()} minMax=${minMaxClampOk.get()} dpi=${dpiChangedOk.get()} placement=${placementLifecycleOk.get()} " +
            "debugErrors=${runRes.debugErrorCount} liveObjects=${runRes.liveObjectCount}"
    )
    check(dispatchersMainOk.get()) { "M3-1 failed: Dispatchers.Main did not dispatch onto the Win32 UI thread!" }
    check(clipboardRoundTripOk.get()) { "M3-1 failed: UTF-16 clipboard round-trip mismatch" }
    check(typedResultRef.get() == "ZeroAWT!") { "M3-1 failed: BasicTextField typing/VK_BACK/WM_SYSCHAR mismatch: '${typedResultRef.get()}'" }
    check(copiedClipboardRef.get() == "ZeroAWT!") { "M3-1 failed: Ctrl+A / Ctrl+C shortcut mismatch: '${copiedClipboardRef.get()}'" }
    check(pastedResultRef.get() == "PastedViaWin32") { "M3-1 failed: Ctrl+V shortcut mismatch: '${pastedResultRef.get()}'" }
    check(doubleClickCountRef.get() == 2) { "M3-1 failed: rapid double-click dropped a press (clicks=${doubleClickCountRef.get()})" }
    check(wheelScrolledIndexRef.get() > 0) { "M3-1 failed: mouse wheel did not scroll LazyColumn (index=${wheelScrolledIndexRef.get()})" }
    check(cursorHandExactOk.get()) { "M3-1 failed: HCURSOR did not match exact IDC_HAND handle!" }
    check(cursorResizeExactOk.get()) { "M3-1 failed: HCURSOR did not match exact IDC_SIZEWE handle!" }
    check(titleWin32Ok.get()) { "M3-1 failed: GetWindowTextW did not match updated title!" }
    check(iconWin32Ok.get()) { "M3-1 failed: WM_GETICON's small and big icons don't follow setIconBgra's Both, Small and Big!" }
    val churn = checkNotNull(iconChurnGrowth.get()) { "M3-1 failed: the icon replacement rounds didn't run" }
    check(churn.first <= 2 && churn.second <= 2) {
        "M3-1 failed: 120 icon replacements grew the process's USER objects by ${churn.first} and GDI objects by ${churn.second}: replaced icons leak"
    }
    checkNotNull(iconsAfterTeardown) { "M3-1 failed: the window's last icons weren't live HICONs before its teardown" }
    check(iconsAfterTeardown == (false to false)) {
        "M3-1 failed: the window's teardown left its last icons alive (big, small)=$iconsAfterTeardown"
    }
    check(darkTitleBarWin32Ok.get()) { "M3-1 failed: DwmGetWindowAttribute dark titlebar not enabled!" }
    check(topmostOk.get()) { "M3-1 failed: alwaysOnTop WS_EX_TOPMOST toggle failed" }
    check(minMaxClampOk.get()) { "M3-1 failed: min/max size clamping failed!" }
    check(dpiChangedOk.get()) { "M3-1 failed: WM_DPICHANGED did not update dpiScale!" }
    check(placementLifecycleOk.get()) { "M3-1 failed: real Win32 placement lifecycle (Max->FS->Min->Restore) failed" }
    check(runRes.debugErrorCount == 0) { "M3-1 failed: debugErrorCount=${runRes.debugErrorCount}" }
    check(runRes.liveObjectCount == 0) { "M3-1 failed: liveObjectCount=${runRes.liveObjectCount}" }
    println("  PASS: all desktop features verified against real Win32 truth with 0 errors/leaks!")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runM3ExceptionHandlerResilience() {
    println("[M3-2] Testing DirectCompositionExceptionHandler resilience (draw, click, and LaunchedEffect exceptions)...")
    val caughtMessages = CopyOnWriteArrayList<String>()
    val postRecoveryClicks = AtomicInteger(0)
    val postRecoveryFrames = AtomicInteger(0)
    val throwClickBtnRect = AtomicReference<Rect?>(null)
    val okClickBtnRect = AtomicReference<Rect?>(null)
    val triggerDrawThrow = mutableStateOf(false)
    val triggerCoroutineThrow = mutableStateOf(false)
    val winState = DirectCompositionWindowState(initialTitle = "compose-dcomp M3 Exception Handler Test")

    val handler = DirectCompositionExceptionHandler { t ->
        caughtMessages.add(t.message ?: t::class.simpleName.orEmpty())
    }

    var driverThread: Thread? = null
    val runRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 640,
            heightDp = 420,
            x = 120,
            y = 120,
            enableDebugLayer = true,
            vsync = true,
        ),
        exceptionHandler = handler,
        onCloseRequest = { winState.close() },
        onReady = { scope ->
            driverThread = Thread({
                try {
                    Win32TestBridge.setForeground(scope.hwnd)
                    Thread.sleep(150L)

                    scope.runOnUiThread { triggerDrawThrow.value = true }
                    Thread.sleep(80L)
                    scope.runOnUiThread { triggerDrawThrow.value = false }
                    Thread.sleep(80L)

                    throwClickBtnRect.get()?.let { r ->
                        Win32TestBridge.postClick(
                            scope.hwnd,
                            ((r.left + r.right) * 0.5f).roundToInt(),
                            ((r.top + r.bottom) * 0.5f).roundToInt(),
                        )
                    }
                    Thread.sleep(100L)

                    val before = winState.composePresentCount
                    okClickBtnRect.get()?.let { r ->
                        Win32TestBridge.postClick(
                            scope.hwnd,
                            ((r.left + r.right) * 0.5f).roundToInt(),
                            ((r.top + r.bottom) * 0.5f).roundToInt(),
                        )
                    }
                    Thread.sleep(140L)
                    postRecoveryFrames.set((winState.composePresentCount - before).toInt())

                    scope.runOnUiThread { triggerCoroutineThrow.value = true }
                    Thread.sleep(120L)
                } finally {
                    winState.close()
                }
            }, "m3-exception-driver").apply {
                isDaemon = true
                start()
            }
        },
    ) {
        var recoveredCount by remember { mutableIntStateOf(0) }

        if (triggerCoroutineThrow.value) {
            LaunchedEffect(Unit) {
                throw IllegalStateException("M3_COROUTINE_BOOM")
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF151C2B))
                .drawBehind {
                    if (triggerDrawThrow.value) {
                        throw RuntimeException("M3_DRAW_BOOM")
                    }
                }
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFE53935))
                    .clickable { throw IllegalArgumentException("M3_CLICK_BOOM") }
                    .onGloballyPositioned { throwClickBtnRect.set(it.boundsInWindow()) }
                    .padding(14.dp)
            ) {
                BasicText("Faulty Click Button", style = TextStyle(color = Color.White, fontSize = 14.sp))
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF43A047))
                    .clickable {
                        recoveredCount++
                        postRecoveryClicks.incrementAndGet()
                    }
                    .onGloballyPositioned { okClickBtnRect.set(it.boundsInWindow()) }
                    .padding(14.dp)
            ) {
                BasicText("Healthy Recovery Button ($recoveredCount)", style = TextStyle(color = Color.White, fontSize = 14.sp))
            }
        }
    }
    driverThread?.join(2000L)

    val hasDraw = caughtMessages.any { it.contains("M3_DRAW_BOOM") }
    val hasCoro = caughtMessages.any { it.contains("M3_COROUTINE_BOOM") }
    val hasClick = caughtMessages.any { it.contains("M3_CLICK_BOOM") }
    println(
        "  caught=${caughtMessages.size} (draw=$hasDraw, coroutine=$hasCoro, click=$hasClick) " +
            "postRecoveryClicks=${postRecoveryClicks.get()} postRecoveryFrames=${postRecoveryFrames.get()} " +
            "debugErrors=${runRes.debugErrorCount} liveObjects=${runRes.liveObjectCount}"
    )
    check(hasDraw && hasCoro && hasClick) {
        "M3-2 failed: expected draw/coroutine/click exceptions to reach handler, got $caughtMessages"
    }
    check(postRecoveryClicks.get() >= 1) { "M3-2 failed: render/event loop wedged after exceptions!" }
    check(postRecoveryFrames.get() >= 1) { "M3-2 failed: Compose did not render after exception recovery!" }
    check(runRes.debugErrorCount == 0) { "M3-2 failed: debugErrorCount=${runRes.debugErrorCount}" }
    check(runRes.liveObjectCount == 0) { "M3-2 failed: liveObjectCount=${runRes.liveObjectCount}" }
    println("  PASS: all 3 exception classes caught cleanly, render loop stayed responsive, 0 errors/leaks!")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runM3MultiThreadedRectManagerStress() {
    println("[M3-3] Running 8-thread Compose recomposition + RectManager debounce stress test (off-EDT)...")
    val uiThreadId = Thread.currentThread().threadId()
    val wrongThreadViolations = AtomicInteger(0)
    val rectCallbacks = AtomicInteger(0)
    val backgroundWrites = AtomicInteger(0)
    val caughtExceptions = CopyOnWriteArrayList<Throwable>()

    val sharedCounter = mutableIntStateOf(0)
    val sharedOffsetX = mutableIntStateOf(0)
    val sharedWidthDp = mutableIntStateOf(160)
    val sharedItemCount = mutableIntStateOf(10)

    val winState = DirectCompositionWindowState(initialTitle = "compose-dcomp M3 Multi-Thread Stress")

    val runRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 820,
            heightDp = 540,
            x = 110,
            y = 110,
            enableDebugLayer = true,
            vsync = true,
        ),
        exceptionHandler = DirectCompositionExceptionHandler { t -> caughtExceptions.add(t) },
        onCloseRequest = { winState.close() },
    ) {
        DisposableEffect(Unit) {
            val running = AtomicBoolean(true)
            val workers = (0 until 8).map { workerIdx ->
                Thread({
                    var iter = 0
                    while (running.get()) {
                        iter++
                        when (workerIdx % 4) {
                            0 -> sharedCounter.intValue = iter + workerIdx * 10000
                            1 -> sharedOffsetX.intValue = (iter * 7 + workerIdx * 13) % 240
                            2 -> sharedWidthDp.intValue = 120 + ((iter * 11 + workerIdx * 17) % 220)
                            3 -> sharedItemCount.intValue = 6 + ((iter + workerIdx) % 18)
                        }
                        backgroundWrites.incrementAndGet()
                        if (iter % 4 == 0) {
                            try {
                                Thread.sleep(1L)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }
                }, "m3-stress-worker-$workerIdx").apply {
                    isDaemon = true
                    start()
                }
            }

            onDispose {
                running.set(false)
                workers.forEach { it.interrupt() }
                workers.forEach { it.join(1000L) }
            }
        }

        LaunchedEffect(Unit) {
            delay(1600L)
            windowState.close()
        }

        if (Thread.currentThread().threadId() != uiThreadId) {
            wrongThreadViolations.incrementAndGet()
        }

        val c = sharedCounter.intValue
        val ox = sharedOffsetX.intValue
        val wDp = sharedWidthDp.intValue
        val nItems = sharedItemCount.intValue

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF101724))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BasicText(
                text = "Multi-thread stress: counter=$c offset=$ox width=${wDp}dp items=$nItems",
                style = TextStyle(color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
            )

            Box(
                modifier = Modifier
                    .offset { IntOffset(ox, 0) }
                    .width(wDp.dp)
                    .height(48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF7C4DFF))
                    .onLayoutRectChanged(debounceMillis = 8L) {
                        if (Thread.currentThread().threadId() != uiThreadId) {
                            wrongThreadViolations.incrementAndGet()
                        }
                        rectCallbacks.incrementAndGet()
                    },
                contentAlignment = Alignment.Center,
            ) {
                BasicText("Moving Rect #$c", style = TextStyle(color = Color.White, fontSize = 13.sp))
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color(0xFF172033))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                repeat(nItems) { idx ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(22.dp)
                            .background(if (idx % 2 == 0) Color(0xFF22304A) else Color(0xFF1B273C))
                            .onLayoutRectChanged(debounceMillis = 12L) {
                                if (Thread.currentThread().threadId() != uiThreadId) {
                                    wrongThreadViolations.incrementAndGet()
                                }
                                rectCallbacks.incrementAndGet()
                            }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        BasicText("Dynamic Node #$idx (tick=$c)", style = TextStyle(color = Color(0xFFCFD8DC), fontSize = 11.sp))
                    }
                }
            }
        }
    }

    println(
        "  backgroundWrites=${backgroundWrites.get()} composePresents=${runRes.composePresentCount} " +
            "rectCallbacks=${rectCallbacks.get()} wrongThreadViolations=${wrongThreadViolations.get()} " +
            "exceptions=${caughtExceptions.size} debugErrors=${runRes.debugErrorCount} liveObjects=${runRes.liveObjectCount}"
    )
    check(backgroundWrites.get() >= 2000) { "M3-3 failed: expected >= 2000 off-thread state mutations, got ${backgroundWrites.get()}" }
    check(rectCallbacks.get() >= 20) { "M3-3 failed: expected >= 20 debounced RectManager callbacks, got ${rectCallbacks.get()}" }
    check(wrongThreadViolations.get() == 0) { "M3-3 failed: ${wrongThreadViolations.get()} callbacks ran off the Win32 UI thread!" }
    check(caughtExceptions.isEmpty()) { "M3-3 failed: unexpected exceptions during stress test: $caughtExceptions" }
    check(runRes.debugErrorCount == 0) { "M3-3 failed: debugErrorCount=${runRes.debugErrorCount}" }
    check(runRes.liveObjectCount == 0) { "M3-3 failed: liveObjectCount=${runRes.liveObjectCount}" }
    println("  PASS: 8-thread recomposition + RectManager stress test passed with 0 races, 0 exceptions, 0 errors/leaks!")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runM3WarpSoftwareFallback() {
    println("[M3-4] Verifying WARP software D3D12 fallback (SampleApp subprocess + visual capture + 0 AWT/errors/leaks)...")

    // A synthetic underlay presenting on WARP before its window shows: DWM may take none of those frames until the window
    // shows (it did take them while another app kept presenting, Edge on the test VM), so a producer that waited for one
    // hung the window's thread before the window ever showed, and a queue waiting for DWM may never run. On WARP the
    // underlay now holds its frames until the window is visible. A hang is this child's timeout.
    val preValues = runWarpPreShowChild("m3-warp-preshow", WARP_PRESHOW_MARK, "the pre-show WARP underlay child")
    val preLine = preValues.getValue("line")
    check(preValues["visibleAtFrames"] == "false") { "M3-4 failed: the pre-show child's frames weren't before the window showed: $preLine" }
    val preShowPresents = preValues["preShowPresents"]?.toLongOrNull() ?: -1L
    check(preShowPresents == 0L) { "M3-4 failed: the WARP underlay presented before its window showed: $preLine" }
    check(preValues["visibleAfterShow"] == "true") { "M3-4 failed: the pre-show child's window never showed: $preLine" }
    check(preValues["sizeAfterShow"] == "400x300") {
        "M3-4 failed: the resize made before the window showed wasn't applied once it showed, with no further frame: $preLine"
    }
    check((preValues["afterShowPresents"]?.toLongOrNull() ?: -1L) > 0L) {
        "M3-4 failed: the underlay presented nothing once its window showed: $preLine"
    }
    check(preValues["released"] == "true") { "M3-4 failed: the closed underlay didn't release its swap chain once its window was gone: $preLine" }

    // The same frames into many underlays, then the window closes before it ever shows: closing them (on the window's
    // thread) mustn't wait for their queues, and none may keep its objects once the window is gone (a queue that waited
    // for DWM there never ran, so each kept a thread, queue and swap chain for the life of the process).
    val closeValues = runWarpPreShowChild("m3-warp-preshow-close", WARP_PRESHOW_CLOSE_MARK, "WARP underlays closed before their window showed")
    val closeLine = closeValues.getValue("line")
    check(closeValues["visibleAtClose"] == "false") { "M3-4 failed: the closing child's window showed: $closeLine" }
    check((closeValues["closeMs"]?.toLongOrNull() ?: -1L) in 0L..1000L) { "M3-4 failed: closing the underlays waited for their queues: $closeLine" }
    check(closeValues["released"] == "$WARP_PRESHOW_CLOSE_UNDERLAYS/$WARP_PRESHOW_CLOSE_UNDERLAYS") {
        "M3-4 failed: underlays closed before their window showed kept their objects: $closeLine"
    }

    // The window's first show minimized: it's visible (WS_VISIBLE) but DWM takes no buffer, so the underlays present
    // nothing until it's restored; closed still minimized, they release everything. Restored, each presents its latest
    // frame with no further call; hidden again, nothing.
    for (restore in listOf(false, true)) {
        val child = if (restore) "m3-warp-minimized-restore" else "m3-warp-minimized-close"
        val v = runWarpPreShowChild(child, WARP_MINIMIZED_MARK, "WARP underlays in a window first shown minimized ($child)")
        val line = v.getValue("line")
        check(v["iconicAtShow"] == "true") { "M3-4 failed: $child's window didn't show minimized: $line" }
        check(v["presentsWhileMinimized"] == "0") { "M3-4 failed: $child's underlays presented while minimized: $line" }
        check(v["released"] == "$WARP_MINIMIZED_UNDERLAYS/$WARP_MINIMIZED_UNDERLAYS") { "M3-4 failed: $child's underlays kept their objects: $line" }
        if (restore) {
            check(v["presentedAfterRestore"] == "$WARP_MINIMIZED_UNDERLAYS") { "M3-4 failed: not every underlay presented its pending frame once restored: $line" }
            check(v["presentsWhileHidden"] == "0") { "M3-4 failed: the underlays presented while the window was hidden: $line" }
        }
    }

    val sub = runSampleSubprocess(
        extraJvmArgs = listOf("-Xlog:class+load"),
        appArgs = listOf("--prefer-warp", "--debug-layer", "--auto-exit-frames", "20"),
    )
    val summaryLine = sub.output.lineSequence().lastOrNull { it.startsWith("RESULT_SUMMARY ") }
    println("  subprocess exitCode=${sub.exitCode} summary=$summaryLine awtClasses=${sub.awtClasses.size}")
    check(sub.exitCode == 0) { "M3-4 subprocess failed: exitCode=${sub.exitCode}\n${sub.output.takeLast(3000)}" }
    check(sub.summary["isWarp"] == "true") { "M3-4 failed: expected isWarp=true, got ${sub.summary["isWarp"]}" }
    check(sub.summary["adapter"]?.contains("Microsoft Basic Render Driver", ignoreCase = true) == true) {
        "M3-4 failed: expected Microsoft Basic Render Driver, got ${sub.summary["adapter"]}"
    }
    check((sub.summary["debugErrors"]?.toIntOrNull() ?: -1) == 0) { "M3-4 failed: WARP debugErrors=${sub.summary["debugErrors"]}" }
    check((sub.summary["liveObjects"]?.toIntOrNull() ?: -1) == 0) { "M3-4 failed: WARP liveObjects=${sub.summary["liveObjects"]}" }
    check(sub.awtClasses.isEmpty()) { "M3-4 failed: ${sub.awtClasses.size} AWT classes loaded under WARP" }

    val capRef = AtomicReference<CapturedFrame?>(null)
    val underlayRectRef = AtomicReference<Rect?>(null)
    val warpState = DirectCompositionWindowState(initialTitle = "compose-dcomp M3 WARP Fallback Capture")
    val warpRes = runDirectCompositionWindow(
        state = warpState,
        config = DirectCompositionConfig(
            title = warpState.title,
            widthDp = 820,
            heightDp = 500,
            x = 100,
            y = 100,
            darkTitleBar = true,
            preferWarp = true,
            enableDebugLayer = true,
            vsync = true,
        ),
        onCloseRequest = { warpState.close() },
    ) {
        var planeState by remember { mutableStateOf<CompositionPlane?>(null) }
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }

        DisposableEffect(Unit) {
            val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val synth = createSyntheticUnderlay(480, 360)
            plane.attachDxgiSwapChain(synth.swapChainHandle)
            synth.renderFrame(1.4f)
            synthRef.set(synth)
            planeState = plane
            onDispose {
                planeState = null
                synthRef.getAndSet(null)?.close()
                plane.close()
            }
        }

        LaunchedEffect(Unit) {
            try {
                Win32TestBridge.setForeground(hwnd)
                delay(200L)
                Win32TestBridge.dwmFlush()
                val cap = Win32TestBridge.captureClient(hwnd)
                capRef.set(cap)
                if (cap != null) {
                    PngWriter.writeBgraPng(Win32TestBridge.capturesDir.resolve("m3_warp_capture.png"), cap.bgra, cap.width, cap.height)
                }
            } finally {
                windowState.close()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xF0151C2C), Color(0xF0202A40))))
                .padding(16.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(10.dp))
                    .border(2.dp, Color(0xFFFFB74D), RoundedCornerShape(10.dp))
            ) {
                planeState?.let { p ->
                    NativeUnderlayPlane(
                        plane = p,
                        modifier = Modifier.fillMaxSize(),
                        punchTransparentHole = true,
                        onBoundsPxChanged = { r ->
                            underlayRectRef.set(r)
                            synthRef.get()?.resize(r.width.roundToInt().coerceAtLeast(1), r.height.roundToInt().coerceAtLeast(1))
                        },
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(14.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xB80B101C))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    BasicText(
                        text = "WARP Software Fallback: ${windowState.adapterName}",
                        style = TextStyle(color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                    )
                }
            }
        }
    }

    val cap = checkNotNull(capRef.get()) { "M3-4 failed: WARP capture returned null" }
    check(!cap.isUniformWhiteOrBlank()) { "M3-4 failed: WARP capture was blank!" }
    val uRect = checkNotNull(underlayRectRef.get()) { "M3-4 failed: underlay bounds missing" }
    val greenHits = cap.countGreenBorderPixels(
        uRect.left.roundToInt(), uRect.top.roundToInt(), uRect.right.roundToInt(), uRect.bottom.roundToInt()
    )
    println(
        "  WARP capture=${cap.width}x${cap.height}, blank=false, greenHits=$greenHits, " +
            "adapter=\"${warpRes.adapterName}\", debugErrors=${warpRes.debugErrorCount}, liveObjects=${warpRes.liveObjectCount}"
    )
    check(warpRes.isWarpAdapter) { "M3-4 failed: expected isWarpAdapter=true" }
    check(greenHits >= 50) { "M3-4 failed: expected WARP underlay green border pixels >= 50, got $greenHits" }
    check(warpRes.debugErrorCount == 0) { "M3-4 failed: WARP debugErrorCount=${warpRes.debugErrorCount}" }
    check(warpRes.liveObjectCount == 0) { "M3-4 failed: WARP liveObjectCount=${warpRes.liveObjectCount}" }
    println("  PASS: WARP software fallback rendered cleanly with 2-plane compositing, 0 AWT classes, 0 errors/leaks!")
}

private const val WARP_PRESHOW_MARK = "WARP_PRESHOW"
private const val WARP_PRESHOW_CLOSE_MARK = "WARP_PRESHOW_CLOSE"
private const val WARP_PRESHOW_CLOSE_UNDERLAYS = 12
private const val WARP_MINIMIZED_MARK = "WARP_MINIMIZED"
private const val WARP_MINIMIZED_UNDERLAYS = 4
private const val WARP_PRESHOW_FRAMES = 8

/**
 * Waits up to timeoutMs for the swap chain (whose one reference the caller holds) to have no other reference; releases
 * the caller's. The references there were at the end.
 */
private fun releaseAndCountOthers(swapChain: Long, timeoutMs: Long): Int {
    val by = System.nanoTime() + timeoutMs * 1_000_000L
    var refs = Win32TestBridge.comRefCount(swapChain)
    while (refs > 1 && System.nanoTime() < by) {
        Thread.sleep(50L)
        refs = Win32TestBridge.comRefCount(swapChain)
    }
    Win32TestBridge.comRelease(swapChain)
    return refs - 1
}

/** Runs a WARP pre-show child (30 s at most: a hang is its timeout); its result line's values, and the line as `line`. */
private fun runWarpPreShowChild(child: String, mark: String, what: String): Map<String, String> {
    val run = runSubprocess(
        mainClass = "dev.composedcomp.harness.HarnessMainKt",
        extraJvmArgs = emptyList(),
        appArgs = listOf(child),
        timeoutSeconds = 30L,
    )
    val line = run.output.lineSequence().lastOrNull { it.startsWith("$mark ") }
    println("  $what: exitCode=${run.exitCode} $line")
    check(run.exitCode == 0 && line != null) { "M3-4 failed: $what (child) exited ${run.exitCode}\n${run.output.takeLast(3000)}" }
    val values = Regex("""(\w+)=(\S+)""").findAll(line).associate { it.groupValues[1] to it.groupValues[2] }
    check(values["isWarp"] == "true") { "M3-4 failed: $what didn't run on WARP: $line" }
    return values + ("line" to line)
}

/** The window's first composition (before the window shows), on WARP: an attached underlay renders [WARP_PRESHOW_FRAMES] frames, 20 ms apart, as a producer would. */
@OptIn(UnsafeNativeHandleApi::class)
private fun DirectCompositionWindowScope.renderBeforeShow(plane: CompositionPlane, synth: SyntheticUnderlaySurface): Boolean {
    plane.attachDxgiSwapChain(synth.swapChainHandle)
    val visible = Win32TestBridge.isWindowVisible(hwnd)
    repeat(WARP_PRESHOW_FRAMES) {
        synth.renderFrame(it * 0.05f)
        Thread.sleep(20L)
    }
    return visible
}

/**
 * `m3-warp-preshow`, M3-4's child: on WARP, the window's first composition (before the window shows) renders
 * [WARP_PRESHOW_FRAMES] frames into an attached synthetic underlay and resizes it. Once the window shows, waits (5 s
 * at most) for the resize to be applied with no further frame, then renders until a frame is presented, and closes
 * the window (the plane first, then the underlay). Prints whether the window was visible at those frames and after,
 * the frames presented before it showed, the buffers' size once it showed, the frames presented after, and whether
 * the underlay released its swap chain (5 s at most) once the window was gone.
 */
@OptIn(UnsafeNativeHandleApi::class)
internal fun runM3WarpPreShowProbe() {
    val visibleAtFrames = AtomicReference<Boolean?>(null)
    val preShowPresents = AtomicLong(-1L)
    val visibleAfterShow = AtomicReference<Boolean?>(null)
    val sizeAfterShow = AtomicReference<String?>(null)
    val afterShowPresents = AtomicLong(-1L)
    val swapChain = AtomicLong(0L)
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp M3 WARP underlay before show")
    val res = runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(title = state.title, widthDp = 480, heightDp = 320, preferWarp = true, vsync = true),
        onCloseRequest = { state.close() },
    ) {
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }
        DisposableEffect(Unit) {
            val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val synth = createSyntheticUnderlay(320, 240)
            swapChain.set(synth.swapChainHandle.also { Win32TestBridge.comAddRef(it) })
            visibleAtFrames.set(renderBeforeShow(plane, synth))
            preShowPresents.set(synth.presentCount)
            synth.resize(400, 300)
            synthRef.set(synth)
            onDispose {
                plane.close()
                synthRef.getAndSet(null)?.close()
            }
        }
        LaunchedEffect(Unit) {
            try {
                val synth = synthRef.get() ?: return@LaunchedEffect
                val sc = synth.swapChainHandle
                val shownBy = System.nanoTime() + 5_000_000_000L
                while (!Win32TestBridge.isWindowVisible(hwnd) && System.nanoTime() < shownBy) delay(16L)
                visibleAfterShow.set(Win32TestBridge.isWindowVisible(hwnd))
                val resizedBy = System.nanoTime() + 5_000_000_000L
                while (Win32TestBridge.swapChainSize(sc) != (400 to 300) && System.nanoTime() < resizedBy) delay(16L)
                sizeAfterShow.set(Win32TestBridge.swapChainSize(sc).let { (w, h) -> "${w}x$h" })
                val before = synth.presentCount
                val presentedBy = System.nanoTime() + 5_000_000_000L
                var phase = 1f
                while (synth.presentCount <= before && System.nanoTime() < presentedBy) {
                    synth.renderFrame(phase)
                    phase += 0.05f
                    delay(16L)
                }
                afterShowPresents.set(synth.presentCount - before)
            } finally {
                windowState.close()
            }
        }
        Box(modifier = Modifier.fillMaxSize())
    }
    println(
        "$WARP_PRESHOW_MARK visibleAtFrames=${visibleAtFrames.get()} preShowPresents=${preShowPresents.get()} " +
            "visibleAfterShow=${visibleAfterShow.get()} sizeAfterShow=${sizeAfterShow.get()} " +
            "afterShowPresents=${afterShowPresents.get()} released=${releaseAndCountOthers(swapChain.get(), 5000L) == 0} " +
            "isWarp=${res.isWarpAdapter}"
    )
}

/**
 * `m3-warp-preshow-close`, M3-4's child: on WARP, the window's first composition renders [WARP_PRESHOW_FRAMES] frames
 * into each of [WARP_PRESHOW_CLOSE_UNDERLAYS] attached synthetic underlays, then closes the window, which never shows;
 * the underlays are closed (on the window's thread) while still attached. Prints whether the window was visible at the
 * close, the frames presented, how long the closes took, and how many underlays released their swap chain (5 s at
 * most) once the window was gone.
 */
@OptIn(UnsafeNativeHandleApi::class)
internal fun runM3WarpPreShowCloseProbe() {
    val visibleAtClose = AtomicReference<Boolean?>(null)
    val presents = AtomicLong(0L)
    val closeMs = AtomicLong(-1L)
    val swapChains = CopyOnWriteArrayList<Long>()
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp M3 WARP underlays closed before show")
    val res = runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(title = state.title, widthDp = 480, heightDp = 320, preferWarp = true, vsync = true),
        onCloseRequest = { state.close() },
    ) {
        DisposableEffect(Unit) {
            val underlays = List(WARP_PRESHOW_CLOSE_UNDERLAYS) {
                val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = it)
                val synth = createSyntheticUnderlay(320, 240)
                swapChains += synth.swapChainHandle.also { sc -> Win32TestBridge.comAddRef(sc) }
                renderBeforeShow(plane, synth)
                presents.addAndGet(synth.presentCount)
                plane to synth
            }
            windowState.close()
            onDispose {
                visibleAtClose.set(Win32TestBridge.isWindowVisible(hwnd))
                val start = System.nanoTime()
                for ((_, synth) in underlays) synth.close()
                closeMs.set((System.nanoTime() - start) / 1_000_000L)
                for ((plane, _) in underlays) plane.close()
            }
        }
        Box(modifier = Modifier.fillMaxSize())
    }
    val released = swapChains.count { releaseAndCountOthers(it, 5000L) == 0 }
    println(
        "$WARP_PRESHOW_CLOSE_MARK visibleAtClose=${visibleAtClose.get()} presents=${presents.get()} closeMs=${closeMs.get()} " +
            "released=$released/${swapChains.size} isWarp=${res.isWarpAdapter}"
    )
}

/**
 * `m3-warp-minimized-close` / `m3-warp-minimized-restore`, M3-4's children: on WARP, a window whose first show is
 * minimized. Its first composition renders [WARP_PRESHOW_FRAMES] frames into each of [WARP_MINIMIZED_UNDERLAYS] attached
 * underlays; once it shows (minimized) and 500 ms more, counts their presents. Restoring: restores it and waits (5 s at
 * most) for each underlay to present with no further call, then hides it, renders a frame into each, and counts the
 * presents over 500 ms. Then closes the window (the underlays first) and counts the swap chains released (5 s at most).
 */
@OptIn(UnsafeNativeHandleApi::class)
internal fun runM3WarpMinimizedProbe(restore: Boolean) {
    val iconicAtShow = AtomicReference<Boolean?>(null)
    val presentsWhileMinimized = AtomicLong(-1L)
    val presentedAfterRestore = AtomicInteger(-1)
    val presentsWhileHidden = AtomicLong(-1L)
    val swapChains = CopyOnWriteArrayList<Long>()
    val synths = CopyOnWriteArrayList<SyntheticUnderlaySurface>()
    val state = DirectCompositionWindowState(
        initialTitle = "compose-dcomp M3 WARP underlays, first shown minimized",
        initialPlacementMode = WindowPlacementMode.Minimized,
    )
    val res = runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(title = state.title, widthDp = 480, heightDp = 320, preferWarp = true, vsync = true),
        onCloseRequest = { state.close() },
    ) {
        DisposableEffect(Unit) {
            val planes = List(WARP_MINIMIZED_UNDERLAYS) {
                val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = it)
                val synth = createSyntheticUnderlay(320, 240)
                swapChains += synth.swapChainHandle.also { sc -> Win32TestBridge.comAddRef(sc) }
                renderBeforeShow(plane, synth)
                synths += synth
                plane
            }
            onDispose {
                for (synth in synths) synth.close()
                for (plane in planes) plane.close()
            }
        }
        LaunchedEffect(Unit) {
            try {
                val presents = { synths.sumOf { it.presentCount } }
                val shownBy = System.nanoTime() + 5_000_000_000L
                while (!Win32TestBridge.isWindowVisible(hwnd) && System.nanoTime() < shownBy) delay(16L)
                iconicAtShow.set(Win32TestBridge.isIconic(hwnd))
                delay(500L)
                presentsWhileMinimized.set(presents())
                if (restore) {
                    windowState.placementMode = WindowPlacementMode.Normal
                    val presentedBy = System.nanoTime() + 5_000_000_000L
                    while (synths.any { it.presentCount == 0L } && System.nanoTime() < presentedBy) delay(16L)
                    presentedAfterRestore.set(synths.count { it.presentCount > 0L })
                    windowState.isVisible = false
                    val hiddenBy = System.nanoTime() + 5_000_000_000L
                    while (Win32TestBridge.isWindowVisible(hwnd) && System.nanoTime() < hiddenBy) delay(16L)
                    delay(100L)
                    val before = presents()
                    synths.forEach { it.renderFrame(2f) }
                    delay(500L)
                    presentsWhileHidden.set(presents() - before)
                }
            } finally {
                windowState.close()
            }
        }
        Box(modifier = Modifier.fillMaxSize())
    }
    val released = swapChains.count { releaseAndCountOthers(it, 5000L) == 0 }
    println(
        "$WARP_MINIMIZED_MARK restore=$restore iconicAtShow=${iconicAtShow.get()} presentsWhileMinimized=${presentsWhileMinimized.get()} " +
            "presentedAfterRestore=${presentedAfterRestore.get()} presentsWhileHidden=${presentsWhileHidden.get()} " +
            "released=$released/${swapChains.size} isWarp=${res.isWarpAdapter}"
    )
}

private fun runM3InteractiveNoDesktopModuleProof() {
    println("[M3-5] Running full interactive M3-1 suite (BasicTextField, clipboard, wheel, cursors, Dispatchers.Main, placement) under --limit-modules WITHOUT java.desktop...")
    val sub = runSubprocess(
        mainClass = "dev.composedcomp.harness.HarnessMainKt",
        extraJvmArgs = listOf("--limit-modules", "java.base,java.logging,jdk.unsupported"),
        appArgs = listOf("m3-interactive-only"),
        timeoutSeconds = 60L,
    )
    println("  exitCode=${sub.exitCode}")
    check(sub.exitCode == 0) { "M3-5 failed under --limit-modules without java.desktop:\n${sub.output.takeLast(3000)}" }
    println("  PASS: full interactive desktop feature suite passed with java.desktop & java.datatransfer excluded from the JVM!")
}

private data class WinObservedAppearance(
    val localDark: Boolean,
    val stateTheme: WindowSystemTheme,
    val localDoubleTapMs: Long,
    val stateDoubleClickMs: Long,
    val doubleClickSizePx: IntSize,
)

@OptIn(UnsafeNativeHandleApi::class, InternalComposeUiApi::class)
private fun runM3PlezyFeaturesVerification() {
    println("[M3-6] Event-driven verification: pre-window Main FIFO, Frame 1 initialPlacement + maximized startup + off-monitor clamp + partial-visible preservation, contemporaneous appearance/dblclick, actual hidden HCURSOR, real WM_KEYDOWN utf16CodePoint, sync UI sendKeyEvent, composition survival, separated bare-commit telemetry & real Win32 visibility...")

    val uiThreadId = Thread.currentThread().threadId()
    val preWindowOrder = CopyOnWriteArrayList<String>()
    val preWindowThreadId = AtomicLong(-1L)
    val preWindowFlushed = CompletableDeferred<Unit>()

    // Queue work on Dispatchers.Main BEFORE runDirectCompositionWindow starts (no Thread.sleep!)
    val preScope = CoroutineScope(Dispatchers.Main)
    preScope.launch {
        preWindowThreadId.set(Thread.currentThread().threadId())
        preWindowOrder.add("win-early-1")
    }
    preScope.launch {
        preWindowOrder.add("win-early-2")
        preWindowFlushed.complete(Unit)
    }
    check(preWindowOrder.isEmpty()) { "M3-6 failed: pre-window Dispatchers.Main work ran prematurely: $preWindowOrder" }

    val firstFrameSize = AtomicReference<Pair<Int, Int>?>(null)
    val drawnCallbackCount = AtomicInteger(0)
    val initialPlacementOk = AtomicBoolean(false)
    val offMonitorClampedOk = AtomicBoolean(false)
    val thinSliverPreservedOk = AtomicBoolean(false)
    val thinSliverPlacement = AtomicReference<WindowPlacementSnapshot?>(null)
    val realKeyDownCp = AtomicInteger(0)
    val injectedBackConsumed = AtomicBoolean(false)
    val injectedBackSeen = AtomicBoolean(false)
    val offThreadSendRejected = AtomicBoolean(false)
    val hiddenCursorHandle = AtomicLong(-1L)
    val restoredCursorHandle = AtomicLong(0L)
    val observedAppearance = AtomicReference<WinObservedAppearance?>(null)
    val observedIdentity = AtomicReference<Any?>(null)
    val contentMountCount = AtomicInteger(0)
    val unexpectedDisposeCount = AtomicInteger(0)
    val closingForTestEnd = AtomicBoolean(false)
    val identityPreservedAcrossTransitions = AtomicBoolean(false)
    val bareTelemetrySeparatedOk = AtomicBoolean(false)
    val bareCommitSummary = AtomicReference("")
    val hiddenWin32Visible = AtomicBoolean(true)
    val shownWin32Visible = AtomicBoolean(false)
    val postShowPresentDelta = AtomicLong(0L)
    val imeWin32Summary = AtomicReference("")
    val imeWin32Ok = AtomicBoolean(false)
    val vkProcessKeyLeaked = AtomicBoolean(false)

    val winState = DirectCompositionWindowState(
        initialTitle = "compose-dcomp M3-6 Plezy Features",
        initialDarkTitleBar = true,
    )

    val runRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 500,
            heightDp = 360,
            initialPlacement = WindowPlacementSnapshot(140, 110, 780, 480, WindowPlacementMode.Normal),
            enableDebugLayer = true,
            vsync = true,
        ),
        onFramePresented = { telemetry ->
            drawnCallbackCount.incrementAndGet()
            if (telemetry.composePresentCount == 1L) {
                firstFrameSize.compareAndSet(null, winState.sizePx.width to winState.sizePx.height)
            }
        },
        onCloseRequest = {
            closingForTestEnd.set(true)
            winState.close()
        },
    ) {
        val focusRequester = remember { FocusRequester() }
        val focusedDeferred = remember { CompletableDeferred<Unit>() }
        val pwFocusRequester = remember { FocusRequester() }
        val pwFocusedDeferred = remember { CompletableDeferred<Unit>() }
        val pwFieldState = rememberTextFieldState("SecretPw!99")
        val imeFocusRequester = remember { FocusRequester() }
        val imeFocusedDeferred = remember { CompletableDeferred<Unit>() }
        val imeBlurredDeferred = remember { CompletableDeferred<Unit>() }
        val imeFieldState = rememberTextFieldState("")
        val hoverNoneDeferred = remember { CompletableDeferred<Unit>() }
        val hoverDefaultDeferred = remember { CompletableDeferred<Unit>() }
        val realKeyDeferred = remember { CompletableDeferred<Int>() }
        val settleTargetTick = remember {
            AtomicReference<Triple<Int, CompletableDeferred<Unit>, CompletableDeferred<Unit>>?>(null)
        }
        var tick by remember { mutableIntStateOf(0) }
        var showInnerChrome by remember { mutableStateOf(true) }
        var hideCursorIcon by remember { mutableStateOf(true) }

        suspend fun awaitCommit(
            predicate: (FrameTelemetry) -> Boolean = { true },
            trigger: () -> Unit,
        ): FrameTelemetry {
            val deferred = CompletableDeferred<FrameTelemetry>()
            val reg = addOnFramePresentedListener { telemetry ->
                if (predicate(telemetry)) {
                    deferred.complete(telemetry)
                }
            }
            try {
                trigger()
                return withTimeout(5_000L) { deferred.await() }
            } finally {
                reg.close()
            }
        }

        suspend fun awaitQueuedUiTurn() {
            withTimeout(5_000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    Dispatchers.Main.dispatch(EmptyCoroutineContext, kotlinx.coroutines.Runnable {
                        if (cont.isActive) cont.resume(Unit)
                    })
                }
            }
        }

        LaunchedEffect(Unit) {
            try {
                // 1. Pre-window Main queue flushed FIFO on Win32 UI thread
                withTimeout(5_000L) { preWindowFlushed.await() }

                // 2. Verify initialPlacement applied before Frame 0 graphics creation
                val snap = windowState.capturePlacement()
                initialPlacementOk.set(snap.x == 140 && snap.y == 110 && snap.width == 780 && snap.height == 480)

                // 3. Verify actual hidden Win32 HCURSOR via Win32PointerIcons.None + WM_SETCURSOR(HTCLIENT)
                Win32TestBridge.postMessage(
                    hwnd,
                    Win32TestBridge.WM_MOUSEMOVE,
                    0L,
                    Win32TestBridge.makeLParam(120, 120),
                )
                withTimeout(5_000L) { hoverNoneDeferred.await() }
                Win32TestBridge.sendMessage(hwnd, 0x0020 /* WM_SETCURSOR */, hwnd, 1L /* HTCLIENT */)
                hiddenCursorHandle.set(Win32TestBridge.getCurrentCursorHandle())

                var prevPresents = windowState.composePresentCount
                awaitCommit(predicate = { it.composePresentCount > prevPresents }) {
                    hideCursorIcon = false
                }
                Win32TestBridge.postMessage(
                    hwnd,
                    Win32TestBridge.WM_MOUSEMOVE,
                    0L,
                    Win32TestBridge.makeLParam(130, 130),
                )
                withTimeout(5_000L) { hoverDefaultDeferred.await() }
                Win32TestBridge.sendMessage(hwnd, 0x0020 /* WM_SETCURSOR */, hwnd, 1L /* HTCLIENT */)
                restoredCursorHandle.set(Win32TestBridge.getCurrentCursorHandle())

                // 4. Focus element and verify real Win32 WM_KEYDOWN utf16CodePoint + sync UI sendKeyEvent
                focusRequester.requestFocus()
                withTimeout(5_000L) { focusedDeferred.await() }
                Win32TestBridge.postKeyTap(hwnd, vk = 'A'.code, ch = null)
                val cp = withTimeout(5_000L) { realKeyDeferred.await() }
                realKeyDownCp.set(cp)

                val consumed = sendKeyEvent(KeyEvent(Key.Back, KeyEventType.KeyDown))
                injectedBackConsumed.set(consumed)
                sendKeyEvent(KeyEvent(Key.Back, KeyEventType.KeyUp))
                val rejected = withContext(Dispatchers.Default) {
                    try {
                        sendKeyEvent(KeyEvent(Key.Back, KeyEventType.KeyDown))
                        false
                    } catch (_: IllegalStateException) {
                        true
                    }
                }
                offThreadSendRejected.set(rejected)

                // 5. Composition identity survival across showChrome toggle & confirmed Normal -> Fullscreen -> Normal
                val baselineIdentity = observedIdentity.get()
                prevPresents = windowState.composePresentCount
                awaitCommit(predicate = { it.composePresentCount > prevPresents }) {
                    showInnerChrome = false
                }
                val idAfterHideChrome = observedIdentity.get()

                prevPresents = windowState.composePresentCount
                awaitCommit(predicate = { it.composePresentCount > prevPresents }) {
                    showInnerChrome = true
                }
                val idAfterShowChrome = observedIdentity.get()

                windowState.placementMode = WindowPlacementMode.Fullscreen
                withTimeout(5_000L) {
                    snapshotFlow { windowState.confirmedPlacementMode }.first { it == WindowPlacementMode.Fullscreen }
                }
                val idInFullscreen = observedIdentity.get()

                windowState.placementMode = WindowPlacementMode.Normal
                withTimeout(5_000L) {
                    snapshotFlow { windowState.confirmedPlacementMode }.first { it == WindowPlacementMode.Normal }
                }
                val idAfterExitFullscreen = observedIdentity.get()

                identityPreservedAcrossTransitions.set(
                    baselineIdentity != null &&
                        idAfterHideChrome === baselineIdentity &&
                        idAfterShowChrome === baselineIdentity &&
                        idInFullscreen === baselineIdentity &&
                        idAfterExitFullscreen === baselineIdentity &&
                        contentMountCount.get() == 1 &&
                        unexpectedDisposeCount.get() == 0
                )

                // 6. Off-monitor placement restore uses default origin with saved size unchanged
                val sizeBeforeClamp = windowState.sizePx
                windowState.restorePlacement(WindowPlacementSnapshot(50_000, 50_000, 640, 420, WindowPlacementMode.Normal))
                withTimeout(5_000L) {
                    snapshotFlow { windowState.sizePx }.first {
                        it != sizeBeforeClamp && it.width in 500..640 && it.height in 320..420
                    }
                }
                val sizeAfterClamp = windowState.sizePx
                val clamped = windowState.capturePlacement()
                offMonitorClampedOk.set(clamped.x < 40_000 && clamped.y < 40_000 && clamped.width == 640 && clamped.height == 420)

                // Thin sliver on screen (only 5x8 px corner intersecting monitor — well below old 100x40 threshold!)
                // must be preserved verbatim without moving or shrinking.
                windowState.restorePlacement(WindowPlacementSnapshot(-655, -422, 660, 430, WindowPlacementMode.Normal))
                withTimeout(5_000L) {
                    snapshotFlow { windowState.sizePx }.first {
                        it.width > sizeAfterClamp.width && it.height > sizeAfterClamp.height
                    }
                }
                val sliver = windowState.capturePlacement()
                thinSliverPlacement.set(sliver)
                thinSliverPreservedOk.set(
                    sliver.x == -655 && sliver.y == -422 && sliver.width == 660 && sliver.height == 430
                )

                // 7. Separate drawn-frame telemetry vs static-UI bare parent commits
                val targetTick = tick + 1
                val recomposedTarget = CompletableDeferred<Unit>()
                val drawnTarget = CompletableDeferred<Unit>()
                settleTargetTick.set(Triple(targetTick, recomposedTarget, drawnTarget))
                val settled = awaitCommit(predicate = { drawnTarget.isCompleted }) {
                    tick = targetTick
                }
                settleTargetTick.set(null)

                val drawnBeforeBare = drawnCallbackCount.get()
                val baseCompose = settled.composePresentCount
                val baseFrameNs = settled.lastFrameNanos
                val baseCommit = settled.parentCommitCount

                val bare1 = awaitCommit { requestCommit() }
                val bare2 = awaitCommit { requestCommit() }
                val drawnAfterBare = drawnCallbackCount.get()
                bareCommitSummary.set(
                    "compose=($baseCompose,${bare1.composePresentCount},${bare2.composePresentCount}) " +
                        "commits=($baseCommit,${bare1.parentCommitCount},${bare2.parentCommitCount}) " +
                        "frameNsSame=${bare1.lastFrameNanos == baseFrameNs && bare2.lastFrameNanos == baseFrameNs} " +
                        "commitNsAdv=${bare2.lastCommitNanos >= bare1.lastCommitNanos && bare1.lastCommitNanos > 0L} " +
                        "drawnCb=($drawnBeforeBare->$drawnAfterBare)"
                )
                bareTelemetrySeparatedOk.set(
                    bare1.composePresentCount == baseCompose &&
                        bare2.composePresentCount == baseCompose &&
                        bare1.lastFrameNanos == baseFrameNs &&
                        bare2.lastFrameNanos == baseFrameNs &&
                        bare1.parentCommitCount == baseCommit + 1L &&
                        bare2.parentCommitCount == baseCommit + 2L &&
                        bare1.lastCommitNanos > 0L &&
                        bare2.lastCommitNanos >= bare1.lastCommitNanos &&
                        drawnAfterBare == drawnBeforeBare
                )

                // 8. Hide -> Show -> BringToFront verified against real Win32 IsWindowVisible()
                windowState.isVisible = false
                awaitQueuedUiTurn()
                hiddenWin32Visible.set(Win32TestBridge.isWindowVisible(hwnd))
                val beforeShow = windowState.composePresentCount
                val postShow = awaitCommit(predicate = { it.composePresentCount > beforeShow }) {
                    windowState.isVisible = true
                    windowState.bringToFront()
                    tick++
                }
                shownWin32Visible.set(Win32TestBridge.isWindowVisible(hwnd))
                postShowPresentDelta.set(postShow.composePresentCount - beforeShow)

                // 8b. Live Windows IMM32 CJK IME lifecycle:
                //     - Dissociated while non-text Box has focus (does not hijack shortcuts)
                //     - Stays dissociated on BasicSecureTextField (password field never associates IMM32)
                //     - Associates with real HIMC + positioned composition/candidate window when BasicTextField focuses
                //     - Standalone WM_IME_CHAR fallback commits BMP CJK + surrogate pair without duplication
                //     - Spurious WM_IME_COMPOSITION(0) / WM_IME_ENDCOMPOSITION when not composing preserves selection
                //     - VK_PROCESSKEY (0xE5) filtered out of Compose KeyEvents
                //     - Cleanly dissociated again when focus leaves BasicTextField
                val imeOffBefore = !Win32TestBridge.immHasContext(hwnd)
                pwFocusRequester.requestFocus()
                withTimeout(5_000L) { pwFocusedDeferred.await() }
                awaitQueuedUiTurn()
                val pwImmOff = !Win32TestBridge.immHasContext(hwnd)

                imeFocusRequester.requestFocus()
                withTimeout(5_000L) { imeFocusedDeferred.await() }
                awaitQueuedUiTurn()
                val imeOnFocused = Win32TestBridge.immHasContext(hwnd)
                val compPos = Win32TestBridge.immGetCompositionPos(hwnd)
                val candForm = Win32TestBridge.immGetCandidateForm(hwnd)

                // Standalone WM_IME_CHAR fallback: BMP CJK '漢' (U+6F22) + CJK Ext B surrogate pair (U+20000)
                Win32TestBridge.sendMessage(hwnd, Win32TestBridge.WM_IME_CHAR, 0x6F22L, 1L)
                Win32TestBridge.sendMessage(hwnd, Win32TestBridge.WM_IME_CHAR, 0xD840L, 1L)
                Win32TestBridge.sendMessage(hwnd, Win32TestBridge.WM_IME_CHAR, 0xDC00L, 1L)
                awaitQueuedUiTurn()
                val expectedImeCharText = "漢\uD840\uDC00"
                val imeCharOk = imeFieldState.text.toString() == expectedImeCharText

                // Select '漢' (no composition active) and deliver spurious cancel/end -> selection must stay intact
                imeFieldState.edit { selection = TextRange(0, 1) }
                awaitQueuedUiTurn()
                Win32TestBridge.sendMessage(hwnd, Win32TestBridge.WM_IME_COMPOSITION, 0L, 0L)
                Win32TestBridge.sendMessage(hwnd, Win32TestBridge.WM_IME_ENDCOMPOSITION, 0L, 0L)
                awaitQueuedUiTurn()
                val selPreserved = imeFieldState.text.toString() == expectedImeCharText &&
                    imeFieldState.selection == TextRange(0, 1)

                // Verify VK_PROCESSKEY is not leaked into Compose onKeyEvent
                Win32TestBridge.sendMessage(hwnd, Win32TestBridge.WM_KEYDOWN, 0xE5L /* VK_PROCESSKEY */, 1L)
                awaitQueuedUiTurn()

                focusRequester.requestFocus()
                withTimeout(5_000L) { imeBlurredDeferred.await() }
                awaitQueuedUiTurn()
                val imeOffAfter = !Win32TestBridge.immHasContext(hwnd)

                val candPositioned = compPos != null && candForm != null &&
                    candForm.first != 0 && compPos.first >= 40 && compPos.second >= 180 &&
                    candForm.second >= 40 && candForm.third >= 180
                imeWin32Summary.set(
                    "offBefore=$imeOffBefore pwOff=$pwImmOff onFocus=$imeOnFocused compPos=$compPos cand=$candForm " +
                        "imeCharOk=$imeCharOk(len=${imeFieldState.text.length}) selPreserved=$selPreserved " +
                        "vkProcessFiltered=${!vkProcessKeyLeaked.get()} offAfter=$imeOffAfter"
                )
                imeWin32Ok.set(
                    imeOffBefore && pwImmOff && imeOnFocused && candPositioned &&
                        imeCharOk && selPreserved && !vkProcessKeyLeaked.get() && imeOffAfter
                )
            } finally {
                closingForTestEnd.set(true)
                preScope.cancel()
                windowState.close()
            }
        }

        // Capture contemporaneous appearance & input metrics in a single composition pass
        val localDark = isSystemInDarkTheme()
        val localViewConfig = LocalViewConfiguration.current
        observedAppearance.set(
            WinObservedAppearance(
                localDark = localDark,
                stateTheme = windowState.systemTheme,
                localDoubleTapMs = localViewConfig.doubleTapTimeoutMillis,
                stateDoubleClickMs = windowState.doubleClickTimeoutMillis,
                doubleClickSizePx = windowState.doubleClickSizePx,
            )
        )

        ClientSideWindowFrame(
            scope = this,
            resizable = true,
            showChrome = showInnerChrome,
            onCloseRequest = {
                closingForTestEnd.set(true)
                windowState.close()
            },
        ) {
            val identityToken = remember { Any() }
            observedIdentity.set(identityToken)
            DisposableEffect(Unit) {
                contentMountCount.incrementAndGet()
                onDispose {
                    if (!closingForTestEnd.get()) {
                        unexpectedDisposeCount.incrementAndGet()
                    }
                }
            }

            val composedTick = tick
            SideEffect {
                settleTargetTick.get()?.let { (expected, recomposed, _) ->
                    if (composedTick == expected) recomposed.complete(Unit)
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xF0151C2C))
                    .drawBehind {
                        settleTargetTick.get()?.let { (_, recomposed, drawn) ->
                            if (recomposed.isCompleted) drawn.complete(Unit)
                        }
                    }
                    .pointerHoverIcon(if (hideCursorIcon) Win32PointerIcons.None else Win32PointerIcons.Default)
                    .pointerInput(hideCursorIcon) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                if (ev.type == PointerEventType.Enter || ev.type == PointerEventType.Move) {
                                    if (hideCursorIcon) {
                                        hoverNoneDeferred.complete(Unit)
                                    } else {
                                        hoverDefaultDeferred.complete(Unit)
                                    }
                                }
                            }
                        }
                    }
                    .focusRequester(focusRequester)
                    .onFocusChanged { if (it.isFocused) focusedDeferred.complete(Unit) }
                    .focusable()
                    .onKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown) {
                            if (ev.key.keyCode == (0xE5L shl 32)) {
                                vkProcessKeyLeaked.set(true)
                            }
                            if (ev.key == Key.A && ev.utf16CodePoint != 0) {
                                realKeyDeferred.complete(ev.utf16CodePoint)
                                return@onKeyEvent true
                            }
                            if (ev.key == Key.Back) {
                                injectedBackSeen.set(true)
                                return@onKeyEvent true
                            }
                        }
                        false
                    }
                    .padding(16.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    BasicText(
                        text = "M3-6 tick=$tick dark=$localDark dbl=${windowState.doubleClickTimeoutMillis}ms size=${windowState.doubleClickSizePx}",
                        style = TextStyle(color = Color.White, fontSize = 14.sp),
                    )
                    Box(modifier = Modifier.padding(start = 40.dp, top = 180.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            BasicSecureTextField(
                                state = pwFieldState,
                                textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(pwFocusRequester)
                                    .onFocusChanged { st ->
                                        if (st.isFocused) pwFocusedDeferred.complete(Unit)
                                    },
                            )
                            BasicTextField(
                                state = imeFieldState,
                                textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(imeFocusRequester)
                                    .onFocusChanged { st ->
                                        if (st.isFocused) {
                                            imeFocusedDeferred.complete(Unit)
                                        } else if (imeFocusedDeferred.isCompleted) {
                                            imeBlurredDeferred.complete(Unit)
                                        }
                                    },
                            )
                        }
                    }
                }
            }
        }
    }

    // 9. Verify pre-show Maximized startup renders Frame 0 at final maximized client size (0 normal-size flash!)
    val maxFirstFrameSize = AtomicReference<Pair<Int, Int>?>(null)
    val maxFinalSize = AtomicReference<Pair<Int, Int>?>(null)
    val maxIsZoomed = AtomicBoolean(false)
    val maxNormalSavedOk = AtomicBoolean(false)
    val maxState = DirectCompositionWindowState(initialTitle = "compose-dcomp M3-6 Maximized Start")
    val maxRes = runDirectCompositionWindow(
        state = maxState,
        config = DirectCompositionConfig(
            title = maxState.title,
            widthDp = 500,
            heightDp = 360,
            initialPlacement = WindowPlacementSnapshot(120, 100, 700, 440, WindowPlacementMode.Maximized),
            enableDebugLayer = true,
            vsync = true,
        ),
        onFramePresented = { telemetry ->
            if (telemetry.composePresentCount == 1L) {
                maxFirstFrameSize.compareAndSet(null, maxState.sizePx.width to maxState.sizePx.height)
            }
        },
        onReady = { scope ->
            scope.runOnUiThread {
                maxIsZoomed.set(Win32TestBridge.isZoomed(scope.hwnd))
                maxFinalSize.set(maxState.sizePx.width to maxState.sizePx.height)
                val p = maxState.capturePlacement()
                maxNormalSavedOk.set(p.mode == WindowPlacementMode.Maximized && p.width == 700 && p.height == 440)
                maxState.close()
            }
        },
    ) {
        Box(Modifier.fillMaxSize().background(Color(0xFF142434)))
    }

    // 10. Oversized saved window on a disconnected monitor restores at the window's default workspace origin
    //     (screen origin minus primary monitor work-area offset, handling top/left taskbars cleanly)
    //     with the saved size completely unchanged (never shrunk to the active monitor work area!).
    val primaryMetrics = Win32TestBridge.primaryWorkAreaAndMaxTrack()
    val workW = primaryMetrics[0]
    val workH = primaryMetrics[1]
    val maxTrackW = primaryMetrics[2]
    val maxTrackH = primaryMetrics[3]
    val workOffX = primaryMetrics[4]
    val workOffY = primaryMetrics[5]
    val oversizedReqW = (workW + 12).coerceAtMost(maxTrackW)
    val oversizedReqH = (workH + 24).coerceAtMost(maxTrackH)
    check(oversizedReqW > workW && oversizedReqH > workH) {
        "M3-6 setup: expected SM_CX/YMAXTRACK ($maxTrackW x $maxTrackH) > primary rcWork ($workW x $workH)"
    }
    val oversizedCaptured = AtomicReference<WindowPlacementSnapshot?>(null)
    val oversizedState = DirectCompositionWindowState(initialTitle = "compose-dcomp M3-6 Oversized Disconnected")
    val oversizedRes = runDirectCompositionWindow(
        state = oversizedState,
        config = DirectCompositionConfig(
            title = oversizedState.title,
            widthDp = 500,
            heightDp = 360,
            x = 96,
            y = 72,
            visibleOnStart = false,
            initialPlacement = WindowPlacementSnapshot(50_000, 50_000, oversizedReqW, oversizedReqH, WindowPlacementMode.Normal),
            enableDebugLayer = true,
            vsync = true,
        ),
        onReady = { scope ->
            scope.runOnUiThread {
                oversizedCaptured.set(oversizedState.capturePlacement())
                oversizedState.close()
            }
        },
    ) {
        Box(Modifier.fillMaxSize().background(Color(0xFF142434)))
    }
    val oversized = checkNotNull(oversizedCaptured.get()) { "M3-6 failed: oversized disconnected placement was not captured" }
    val expectedWsX = 96 - workOffX
    val expectedWsY = 72 - workOffY
    val oversizedOk = oversized.x == expectedWsX && oversized.y == expectedWsY &&
        oversized.width == oversizedReqW && oversized.height == oversizedReqH &&
        oversized.width > workW && oversized.height > workH &&
        oversized.mode == WindowPlacementMode.Normal

    // 11. Startup / first-frame callback throws: must NOT log & hang a hidden Win32 window;
    //     must skip onReady (on startup show), close/tear down cleanly, and surface the error.
    //     Running this BEFORE step 12 also proves activeHostWindowGate was released and zero
    //     DXGI/D3D12 objects leaked in the process after failed-startup teardown.
    val startupBoom = IllegalStateException("M3_STARTUP_FRAME0_BOOM")
    val startupOnReadyCalled = AtomicBoolean(false)
    val startupHandlerCalled = AtomicBoolean(false)
    var startupCaught: Throwable? = null
    try {
        val st = DirectCompositionWindowState(initialTitle = "compose-dcomp M3-6 Startup Frame0 Throw")
        runDirectCompositionWindow(
            state = st,
            config = DirectCompositionConfig(
                title = st.title,
                widthDp = 420,
                heightDp = 280,
                visibleOnStart = true,
                enableDebugLayer = true,
                vsync = true,
            ),
            exceptionHandler = DirectCompositionExceptionHandler { startupHandlerCalled.set(true) },
            onFramePresented = { throw startupBoom },
            onReady = { startupOnReadyCalled.set(true) },
        ) {
            Box(Modifier.fillMaxSize().background(Color(0xFF221A33)))
        }
    } catch (t: Throwable) {
        startupCaught = t
    }
    val startupThrowOk = (startupCaught === startupBoom) && !startupOnReadyCalled.get() && !startupHandlerCalled.get()

    val firstShowBoom = IllegalStateException("M3_FIRST_SHOW_FRAME0_BOOM")
    val firstShowAfterSetReached = AtomicBoolean(false)
    val firstShowHandlerCalled = AtomicBoolean(false)
    val firstShowHwndVisible = AtomicBoolean(true)
    var firstShowCaught: Throwable? = null
    try {
        val st = DirectCompositionWindowState(initialTitle = "compose-dcomp M3-6 FirstShow Frame0 Throw")
        val hwndRef = AtomicLong(0L)
        runDirectCompositionWindow(
            state = st,
            config = DirectCompositionConfig(
                title = st.title,
                widthDp = 420,
                heightDp = 280,
                visibleOnStart = false,
                enableDebugLayer = true,
                vsync = true,
            ),
            exceptionHandler = DirectCompositionExceptionHandler { firstShowHandlerCalled.set(true) },
            onFramePresented = {
                val h = hwndRef.get()
                firstShowHwndVisible.set(if (h != 0L) Win32TestBridge.isWindowVisible(h) else false)
                throw firstShowBoom
            },
            onReady = { scope ->
                hwndRef.set(scope.hwnd)
                st.isVisible = true
                firstShowAfterSetReached.set(true)
            },
        ) {
            Box(Modifier.fillMaxSize().background(Color(0xFF221A33)))
        }
    } catch (t: Throwable) {
        firstShowCaught = t
    }
    val firstShowThrowOk = (firstShowCaught === firstShowBoom) &&
        !firstShowAfterSetReached.get() &&
        !firstShowHandlerCalled.get() &&
        !firstShowHwndVisible.get()
    val startupFailureOk = startupThrowOk && firstShowThrowOk

    // 12. Nested show/hide/close regression: start hidden, show in onReady, hide (and in the second
    //     run also close) in the first onFramePresented -> HWND must NEVER become visible.
    fun runNestedVisibilityCase(closeInCallback: Boolean): Triple<Boolean, Int, Int> {
        val hwndRef = AtomicLong(0L)
        val frameSeen = AtomicBoolean(false)
        val visInCb = AtomicBoolean(true)
        val visAfterShow = AtomicBoolean(true)
        val stateAfterShow = AtomicBoolean(true)
        val st = DirectCompositionWindowState(initialTitle = "compose-dcomp M3-6 Nested Show/Hide")
        val res = runDirectCompositionWindow(
            state = st,
            config = DirectCompositionConfig(
                title = st.title,
                widthDp = 420,
                heightDp = 280,
                visibleOnStart = false,
                enableDebugLayer = true,
                vsync = true,
            ),
            onFramePresented = {
                if (frameSeen.compareAndSet(false, true)) {
                    val h = hwndRef.get()
                    visInCb.set(if (h != 0L) Win32TestBridge.isWindowVisible(h) else false)
                    st.isVisible = false
                    if (closeInCallback) {
                        st.close()
                    }
                }
            },
            onReady = { scope ->
                hwndRef.set(scope.hwnd)
                st.isVisible = true
                visAfterShow.set(Win32TestBridge.isWindowVisible(scope.hwnd))
                stateAfterShow.set(st.isVisible)
                if (!closeInCallback) {
                    st.close()
                }
            },
        ) {
            Box(Modifier.fillMaxSize().background(Color(0xFF1A2233)))
        }
        val ok = frameSeen.get() && !visInCb.get() && !visAfterShow.get() && !stateAfterShow.get() &&
            res.debugErrorCount == 0 && res.liveObjectCount == 0
        return Triple(ok, res.debugErrorCount, res.liveObjectCount)
    }

    val (nestedHideOnlyOk, nestedHideOnlyErrs, nestedHideOnlyLeaks) = runNestedVisibilityCase(closeInCallback = false)
    val (nestedHideAndCloseOk, nestedHideCloseErrs, nestedHideCloseLeaks) = runNestedVisibilityCase(closeInCallback = true)
    val nestedHideCloseOk = nestedHideOnlyOk && nestedHideAndCloseOk
    val nestedDebugErrors = nestedHideOnlyErrs + nestedHideCloseErrs
    val nestedLiveObjects = nestedHideOnlyLeaks + nestedHideCloseLeaks

    val appearance = checkNotNull(observedAppearance.get()) { "M3-6 failed: composition never recorded appearance" }
    println(
        "  preWindowMainOnUi=${preWindowThreadId.get() == uiThreadId} order=$preWindowOrder, " +
            "firstFrameSize=${firstFrameSize.get()}, initialPlacementOk=${initialPlacementOk.get()}, " +
            "offMonitorClamped=${offMonitorClampedOk.get()}, thinSliver=(${thinSliverPlacement.get()}, ok=${thinSliverPreservedOk.get()}), " +
            "oversizedDisconnected=($oversized, ok=$oversizedOk), " +
            "appearance=$appearance, hiddenHcursor=${hiddenCursorHandle.get()}, restoredHcursor=${restoredCursorHandle.get()}, " +
            "realKeyDownCp=${realKeyDownCp.get()} ('${realKeyDownCp.get().toChar()}'), " +
            "syncSendKey=(consumed=${injectedBackConsumed.get()}, seen=${injectedBackSeen.get()}, offThreadRejected=${offThreadSendRejected.get()}), " +
            "identityPreserved=${identityPreservedAcrossTransitions.get()} (mounts=${contentMountCount.get()}, disposes=${unexpectedDisposeCount.get()}), " +
            "bareTelemetry=(${bareCommitSummary.get()}, ok=${bareTelemetrySeparatedOk.get()}), " +
            "win32Visible=(hidden=${hiddenWin32Visible.get()}, shown=${shownWin32Visible.get()}, postShowDelta=${postShowPresentDelta.get()}), " +
            "ime=(${imeWin32Summary.get()}, ok=${imeWin32Ok.get()}), " +
            "maxStart=(first=${maxFirstFrameSize.get()}, final=${maxFinalSize.get()}, zoomed=${maxIsZoomed.get()}, savedNormal=${maxNormalSavedOk.get()}, syncResizes=${maxRes.syncResizeCount}), " +
            "startupFail=(startup=$startupThrowOk, firstShow=$firstShowThrowOk, ok=$startupFailureOk), " +
            "nestedHideClose=(hideOnly=$nestedHideOnlyOk, hideAndClose=$nestedHideAndCloseOk, ok=$nestedHideCloseOk), " +
            "debugErrors=${runRes.debugErrorCount + maxRes.debugErrorCount + oversizedRes.debugErrorCount + nestedDebugErrors}, " +
            "liveObjects=${runRes.liveObjectCount + maxRes.liveObjectCount + oversizedRes.liveObjectCount + nestedLiveObjects}"
    )
    check(preWindowThreadId.get() == uiThreadId && preWindowOrder.toList() == listOf("win-early-1", "win-early-2")) {
        "M3-6 failed: pre-window Dispatchers.Main did not flush FIFO onto Win32 UI thread"
    }
    check(initialPlacementOk.get()) { "M3-6 failed: initialPlacement (140,110 780x480) did not apply before first show" }
    check((firstFrameSize.get()?.first ?: 0) > 650 && (firstFrameSize.get()?.second ?: 0) > 380) {
        "M3-6 failed: first visible frame buffer size ${firstFrameSize.get()} did not reflect initialPlacement 780x480"
    }
    check(offMonitorClampedOk.get()) { "M3-6 failed: off-monitor placement restore did not move to default origin with saved size" }
    check(thinSliverPreservedOk.get()) { "M3-6 failed: thin-sliver saved window was moved or resized (${thinSliverPlacement.get()})" }
    check(oversizedOk) { "M3-6 failed: oversized disconnected-monitor window was shrunk or placed at wrong origin ($oversized)" }
    check(appearance.localDark == (appearance.stateTheme == WindowSystemTheme.Dark) && appearance.stateTheme != WindowSystemTheme.Unknown) {
        "M3-6 failed: contemporaneous appearance mismatch ($appearance)"
    }
    check(appearance.stateDoubleClickMs in 100L..2000L && appearance.localDoubleTapMs == appearance.stateDoubleClickMs) {
        "M3-6 failed: contemporaneous doubleClickTimeout mismatch ($appearance)"
    }
    check(appearance.doubleClickSizePx.width > 0 && appearance.doubleClickSizePx.height > 0) {
        "M3-6 failed: invalid doubleClickSizePx=${appearance.doubleClickSizePx}"
    }
    check(hiddenCursorHandle.get() == 0L && restoredCursorHandle.get() != 0L) {
        "M3-6 failed: expected Win32PointerIcons.None HCURSOR=0 and Default!=0, got hidden=${hiddenCursorHandle.get()} restored=${restoredCursorHandle.get()}"
    }
    check(realKeyDownCp.get() == 'a'.code || realKeyDownCp.get() == 'A'.code) {
        "M3-6 failed: real Win32 WM_KEYDOWN did not carry typed utf16CodePoint (got ${realKeyDownCp.get()})"
    }
    check(injectedBackConsumed.get() && injectedBackSeen.get() && offThreadSendRejected.get()) {
        "M3-6 failed: synchronous UI-thread sendKeyEvent contract failed"
    }
    check(identityPreservedAcrossTransitions.get()) {
        "M3-6 failed: composition identity was disposed across showChrome/fullscreen transitions"
    }
    check(bareTelemetrySeparatedOk.get()) {
        "M3-6 failed: bare parent commit telemetry was not cleanly separated from drawn Compose frames (${bareCommitSummary.get()})"
    }
    check(!hiddenWin32Visible.get() && shownWin32Visible.get() && postShowPresentDelta.get() >= 1L) {
        "M3-6 failed: real Win32 visibility or post-show frame failed (hidden=${hiddenWin32Visible.get()}, shown=${shownWin32Visible.get()}, delta=${postShowPresentDelta.get()})"
    }
    check(imeWin32Ok.get()) {
        "M3-6 failed: Windows IMM32 CJK IME association/candidate-positioning check failed (${imeWin32Summary.get()})"
    }
    check(maxIsZoomed.get() && maxFirstFrameSize.get() == maxFinalSize.get() && maxRes.syncResizeCount == 0L && maxNormalSavedOk.get()) {
        "M3-6 failed: pre-show Maximized startup rendered at wrong size or resized after show (first=${maxFirstFrameSize.get()}, final=${maxFinalSize.get()}, syncResizes=${maxRes.syncResizeCount}, zoomed=${maxIsZoomed.get()}, savedNormal=${maxNormalSavedOk.get()})"
    }
    check(startupFailureOk) {
        "M3-6 failed: first-frame failure did not close/teardown and propagate cleanly " +
            "(startup=$startupThrowOk caught=$startupCaught onReady=${startupOnReadyCalled.get()} handler=${startupHandlerCalled.get()}, " +
            "firstShow=$firstShowThrowOk caught=$firstShowCaught afterSet=${firstShowAfterSetReached.get()} hwndVis=${firstShowHwndVisible.get()} handler=${firstShowHandlerCalled.get()})"
    }
    check(nestedHideCloseOk) {
        "M3-6 failed: nested start-hidden -> show-in-onReady -> hide/close-in-first-onFramePresented showed the window " +
            "(hideOnly=$nestedHideOnlyOk, hideAndClose=$nestedHideAndCloseOk)"
    }
    check(runRes.debugErrorCount == 0 && maxRes.debugErrorCount == 0 && oversizedRes.debugErrorCount == 0 && nestedDebugErrors == 0) {
        "M3-6 failed: debugErrorCount=${runRes.debugErrorCount}/${maxRes.debugErrorCount}/${oversizedRes.debugErrorCount}/$nestedDebugErrors"
    }
    check(runRes.liveObjectCount == 0 && maxRes.liveObjectCount == 0 && oversizedRes.liveObjectCount == 0 && nestedLiveObjects == 0) {
        "M3-6 failed: liveObjectCount=${runRes.liveObjectCount}/${maxRes.liveObjectCount}/${oversizedRes.liveObjectCount}/$nestedLiveObjects"
    }
    println("  PASS: All Windows Plezy behavioral checks passed with 0 errors & 0 leaks!")
}
