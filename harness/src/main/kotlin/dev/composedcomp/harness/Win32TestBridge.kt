package dev.composedcomp.harness

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

internal data class CapturedFrame(
    val width: Int,
    val height: Int,
    val bgra: ByteArray,
) {
    fun pixelRgb(x: Int, y: Int): Triple<Int, Int, Int> {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        val idx = (cy * width + cx) * 4
        val b = bgra[idx].toInt() and 0xFF
        val g = bgra[idx + 1].toInt() and 0xFF
        val r = bgra[idx + 2].toInt() and 0xFF
        return Triple(r, g, b)
    }

    fun isUniformWhiteOrBlank(): Boolean {
        if (width <= 0 || height <= 0) return true
        var whiteCount = 0
        var blackCount = 0
        var total = 0
        var firstR = -1
        var firstG = -1
        var firstB = -1
        var uniform = true

        val stepX = (width / 40).coerceAtLeast(1)
        val stepY = (height / 30).coerceAtLeast(1)
        var y = 4
        while (y < height - 4) {
            var x = 4
            while (x < width - 4) {
                val (r, g, b) = pixelRgb(x, y)
                if (firstR < 0) {
                    firstR = r; firstG = g; firstB = b
                } else if (kotlin.math.abs(r - firstR) > 3 || kotlin.math.abs(g - firstG) > 3 || kotlin.math.abs(b - firstB) > 3) {
                    uniform = false
                }
                if (r >= 248 && g >= 248 && b >= 248) whiteCount++
                if (r <= 4 && g <= 4 && b <= 4) blackCount++
                total++
                x += stepX
            }
            y += stepY
        }
        if (total == 0) return true
        val whiteFrac = whiteCount.toDouble() / total
        val blackFrac = blackCount.toDouble() / total
        return uniform || whiteFrac > 0.90 || blackFrac > 0.95
    }

    fun countGreenBorderPixels(left: Int, top: Int, right: Int, bottom: Int): Int {
        var hits = 0
        val l = left.coerceIn(0, width - 1)
        val r = right.coerceIn(l + 1, width)
        val t = top.coerceIn(0, height - 1)
        val b = bottom.coerceIn(t + 1, height)
        for (y in t until b) {
            for (x in l until r) {
                val (pr, pg, pb) = pixelRgb(x, y)
                // Synthetic underlay border is (0.18, 0.92, 0.45) -> RGB ~(46, 235, 115)
                if (pg >= 170 && pr <= 110 && pb in 60..180) {
                    hits++
                }
            }
        }
        return hits
    }
}

/**
 * Direct FFM bridge to Win32 user32.dll / dwmapi.dll and dcomp_host.dll's DWM client-area
 * capture helper. Uses zero AWT/Robot classes.
 */
internal object Win32TestBridge {
    private val linker = Linker.nativeLinker()

    private val dcompLookup: SymbolLookup by lazy {
        val prop = System.getProperty("compose.dcomp.native.path")
        val path = listOfNotNull(
            prop?.let { Path.of(it) },
            Path.of("native/build/dcomp_host.dll"),
            Path.of("../native/build/dcomp_host.dll"),
        ).first { Files.isRegularFile(it) }.toAbsolutePath()
        SymbolLookup.libraryLookup(path, Arena.global())
    }

    private val user32: SymbolLookup by lazy {
        SymbolLookup.libraryLookup("user32.dll", Arena.global())
    }

    private val dwmapi: SymbolLookup by lazy {
        SymbolLookup.libraryLookup("dwmapi.dll", Arena.global())
    }

    private val imm32: SymbolLookup by lazy {
        SymbolLookup.libraryLookup("imm32.dll", Arena.global())
    }

    private val mhCaptureClient = linker.downcallHandle(
        dcompLookup.find("dcomp_capture_hwnd_client_bgra").orElseThrow(),
        FunctionDescriptor.of(
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        )
    )

    private val mhPostMessageW = linker.downcallHandle(
        user32.find("PostMessageW").orElseThrow(),
        FunctionDescriptor.of(
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,
        )
    )

    private val mhSendMessageW = linker.downcallHandle(
        user32.find("SendMessageW").orElseThrow(),
        FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,
        )
    )

    private val mhGetGuiResources = linker.downcallHandle(
        user32.find("GetGuiResources").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
    )

    private val mhGetIconInfo = linker.downcallHandle(
        user32.find("GetIconInfo").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)
    )

    private val mhDeleteObject = linker.downcallHandle(
        SymbolLookup.libraryLookup("gdi32.dll", Arena.global()).find("DeleteObject").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
    )

    private val mhSetForegroundWindow = linker.downcallHandle(
        user32.find("SetForegroundWindow").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
    )

    private val mhMoveWindow = linker.downcallHandle(
        user32.find("MoveWindow").orElseThrow(),
        FunctionDescriptor.of(
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT,
        )
    )

    private val mhEnumDisplaySettingsW = linker.downcallHandle(
        user32.find("EnumDisplaySettingsW").orElseThrow(),
        FunctionDescriptor.of(
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS,
        )
    )

    private val mhGetWindowLongPtrW = linker.downcallHandle(
        user32.find("GetWindowLongPtrW").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
    )

    private val mhIsIconic = linker.downcallHandle(
        user32.find("IsIconic").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
    )

    private val mhIsZoomed = linker.downcallHandle(
        user32.find("IsZoomed").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
    )

    private val mhIsWindowVisible = linker.downcallHandle(
        user32.find("IsWindowVisible").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
    )

    private val mhMonitorFromPoint = linker.downcallHandle(
        user32.find("MonitorFromPoint").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
    )

    private val mhGetMonitorInfoW = linker.downcallHandle(
        user32.find("GetMonitorInfoW").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)
    )

    private val mhGetSystemMetrics = linker.downcallHandle(
        user32.find("GetSystemMetrics").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
    )

    private val mhGetWindowTextW = linker.downcallHandle(
        user32.find("GetWindowTextW").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
    )

    private val mhLoadCursorW = linker.downcallHandle(
        user32.find("LoadCursorW").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG)
    )

    private val mhGetKeyboardState = linker.downcallHandle(
        user32.find("GetKeyboardState").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
    )

    private val mhSetKeyboardState = linker.downcallHandle(
        user32.find("SetKeyboardState").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
    )

    private val mhGetCursor = linker.downcallHandle(
        user32.find("GetCursor").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_LONG)
    )

    private val mhDwmFlush = linker.downcallHandle(
        dwmapi.find("DwmFlush").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT)
    )

    private val mhDwmGetWindowAttribute = linker.downcallHandle(
        dwmapi.find("DwmGetWindowAttribute").orElseThrow(),
        FunctionDescriptor.of(
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_INT,
        )
    )

    private val mhImmGetContext = linker.downcallHandle(
        imm32.find("ImmGetContext").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG)
    )

    private val mhImmReleaseContext = linker.downcallHandle(
        imm32.find("ImmReleaseContext").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG)
    )

    private val mhImmGetCompositionWindow = linker.downcallHandle(
        imm32.find("ImmGetCompositionWindow").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)
    )

    private val mhImmGetCandidateWindow = linker.downcallHandle(
        imm32.find("ImmGetCandidateWindow").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
    )

    const val WM_GETICON = 0x007F
    const val WM_KEYDOWN = 0x0100
    const val WM_KEYUP = 0x0101
    const val WM_CHAR = 0x0102
    const val WM_SYSCHAR = 0x0106
    const val WM_IME_STARTCOMPOSITION = 0x010D
    const val WM_IME_ENDCOMPOSITION = 0x010E
    const val WM_IME_COMPOSITION = 0x010F
    const val WM_IME_CHAR = 0x0286
    const val WM_MOUSEMOVE = 0x0200
    const val WM_LBUTTONDOWN = 0x0201
    const val WM_LBUTTONUP = 0x0202
    const val WM_MOUSEWHEEL = 0x020A
    const val WM_ENTERSIZEMOVE = 0x0231
    const val WM_EXITSIZEMOVE = 0x0232
    const val WM_DPICHANGED = 0x02E0
    const val MK_LBUTTON = 0x0001L
    const val WS_CAPTION = 0x00C00000L
    const val WS_EX_TOPMOST = 0x00000008L
    const val IDC_ARROW = 32512L
    const val IDC_IBEAM = 32513L
    const val IDC_HAND = 32649L
    const val IDC_SIZEWE = 32644L

    val capturesDir: Path = Path.of("harness/build/captures")

    fun makeLParam(low: Int, high: Int): Long =
        ((low and 0xFFFF).toLong()) or (((high and 0xFFFF).toLong()) shl 16)

    fun setForeground(hwnd: Long) {
        mhSetForegroundWindow.invokeExact(hwnd) as Int
    }

    fun postMessage(hwnd: Long, msg: Int, wParam: Long, lParam: Long): Boolean =
        (mhPostMessageW.invokeExact(hwnd, msg, wParam, lParam) as Int) != 0

    fun sendMessage(hwnd: Long, msg: Int, wParam: Long, lParam: Long): Long =
        mhSendMessageW.invokeExact(hwnd, msg, wParam, lParam) as Long

    fun moveWindow(hwnd: Long, x: Int, y: Int, width: Int, height: Int, repaint: Boolean = true): Boolean =
        (mhMoveWindow.invokeExact(hwnd, x, y, width, height, if (repaint) 1 else 0) as Int) != 0

    fun postClick(hwnd: Long, clientX: Int, clientY: Int) {
        val lp = makeLParam(clientX, clientY)
        postMessage(hwnd, WM_MOUSEMOVE, 0L, lp)
        postMessage(hwnd, WM_LBUTTONDOWN, MK_LBUTTON, lp)
        postMessage(hwnd, WM_LBUTTONUP, 0L, lp)
    }

    fun postKeyTap(hwnd: Long, vk: Int, ch: Char? = null) {
        postMessage(hwnd, WM_KEYDOWN, vk.toLong(), 0x00000001L)
        if (ch != null) {
            postMessage(hwnd, WM_CHAR, ch.code.toLong(), 0x00000001L)
        }
        postMessage(hwnd, WM_KEYUP, vk.toLong(), 0xC0000001L)
    }

    fun postTypedText(hwnd: Long, text: String) {
        for (ch in text) {
            postMessage(hwnd, WM_CHAR, ch.code.toLong(), 0x00000001L)
        }
    }

    fun sendKeyWithCtrl(hwnd: Long, vk: Int) = Arena.ofConfined().use { arena ->
        val orig = arena.allocate(256L)
        val mod = arena.allocate(256L)
        mhGetKeyboardState.invokeExact(orig) as Int
        MemorySegment.copy(orig, 0L, mod, 0L, 256L)
        mod.set(ValueLayout.JAVA_BYTE, 0x11L, 0x80.toByte())
        mod.set(ValueLayout.JAVA_BYTE, 0xA2L, 0x80.toByte())
        mhSetKeyboardState.invokeExact(mod) as Int
        try {
            sendMessage(hwnd, WM_KEYDOWN, vk.toLong(), 0x00000001L)
            sendMessage(hwnd, WM_KEYUP, vk.toLong(), 0xC0000001L)
        } finally {
            mhSetKeyboardState.invokeExact(orig) as Int
        }
    }

    fun postWheel(hwnd: Long, screenX: Int, screenY: Int, wheelDelta: Int) {
        val wp = ((wheelDelta and 0xFFFF).toLong()) shl 16
        val lp = makeLParam(screenX, screenY)
        postMessage(hwnd, WM_MOUSEWHEEL, wp, lp)
    }

    fun sendDpiChanged(hwnd: Long, dpi: Int, left: Int, top: Int, right: Int, bottom: Int) = Arena.ofConfined().use { arena ->
        val rect = arena.allocate(16L, 4L)
        rect.set(ValueLayout.JAVA_INT, 0L, left)
        rect.set(ValueLayout.JAVA_INT, 4L, top)
        rect.set(ValueLayout.JAVA_INT, 8L, right)
        rect.set(ValueLayout.JAVA_INT, 12L, bottom)
        val wp = makeLParam(dpi, dpi)
        sendMessage(hwnd, WM_DPICHANGED, wp, rect.address())
    }

    fun getWindowStyle(hwnd: Long): Long =
        mhGetWindowLongPtrW.invokeExact(hwnd, -16 /* GWL_STYLE */) as Long

    fun getWindowExStyle(hwnd: Long): Long =
        mhGetWindowLongPtrW.invokeExact(hwnd, -20 /* GWL_EXSTYLE */) as Long

    fun isIconic(hwnd: Long): Boolean = (mhIsIconic.invokeExact(hwnd) as Int) != 0
    fun isZoomed(hwnd: Long): Boolean = (mhIsZoomed.invokeExact(hwnd) as Int) != 0
    fun isWindowVisible(hwnd: Long): Boolean = (mhIsWindowVisible.invokeExact(hwnd) as Int) != 0

    // COM calls through an object's vtable (the function's address is the handle's first argument).
    private val mhComUlong = linker.downcallHandle(FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG))
    private val mhComHrOut = linker.downcallHandle(
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)
    )

    private fun comMethod(obj: Long, index: Int): MemorySegment {
        val vtable = MemorySegment.ofAddress(obj).reinterpret(ValueLayout.ADDRESS.byteSize()).get(ValueLayout.ADDRESS, 0L)
        return vtable.reinterpret(ValueLayout.ADDRESS.byteSize() * (index + 1)).getAtIndex(ValueLayout.ADDRESS, index.toLong())
    }

    /** IUnknown::AddRef on a COM object the caller keeps alive; returns the new count. */
    fun comAddRef(obj: Long): Int = mhComUlong.invokeExact(comMethod(obj, 1), obj) as Int

    /** IUnknown::Release; returns the new count. */
    fun comRelease(obj: Long): Int = mhComUlong.invokeExact(comMethod(obj, 2), obj) as Int

    /** The references to a COM object the caller holds one of. */
    fun comRefCount(obj: Long): Int {
        comAddRef(obj)
        return comRelease(obj)
    }

    /** IDXGISwapChain1::GetDesc1's buffer size (vtable slot 18). */
    fun swapChainSize(swapChain: Long): Pair<Int, Int> = Arena.ofConfined().use { arena ->
        val desc = arena.allocate(48L, 4L)
        val hr = mhComHrOut.invokeExact(comMethod(swapChain, 18), swapChain, desc) as Int
        check(hr == 0) { "IDXGISwapChain1::GetDesc1 failed: 0x${Integer.toHexString(hr)}" }
        desc.get(ValueLayout.JAVA_INT, 0L) to desc.get(ValueLayout.JAVA_INT, 4L)
    }

    fun immHasContext(hwnd: Long): Boolean {
        val himc = mhImmGetContext.invokeExact(hwnd) as Long
        if (himc != 0L) {
            val ignored = mhImmReleaseContext.invokeExact(hwnd, himc) as Int
            return ignored >= 0
        }
        return false
    }

    /** Returns `(ptCurrentPos.x, ptCurrentPos.y)` from Win32 `ImmGetCompositionWindow`, or null if no HIMC/unset. */
    fun immGetCompositionPos(hwnd: Long): Pair<Int, Int>? = Arena.ofConfined().use { arena ->
        val himc = mhImmGetContext.invokeExact(hwnd) as Long
        if (himc == 0L) return null
        try {
            // COMPOSITIONFORM: DWORD dwStyle (0), POINT ptCurrentPos (4, 8), RECT rcArea (12..24) = 28 bytes
            val cf = arena.allocate(28L, 4L)
            val ok = (mhImmGetCompositionWindow.invokeExact(himc, cf) as Int) != 0
            if (!ok || cf.get(ValueLayout.JAVA_INT, 0L) == 0) return null
            cf.get(ValueLayout.JAVA_INT, 4L) to cf.get(ValueLayout.JAVA_INT, 8L)
        } finally {
            val ignored = mhImmReleaseContext.invokeExact(hwnd, himc) as Int
            if (ignored < 0) error("ImmReleaseContext failed")
        }
    }

    /** Returns `(dwStyle, ptCurrentPos.x, ptCurrentPos.y)` from Win32 `ImmGetCandidateWindow(0)`, or null. */
    fun immGetCandidateForm(hwnd: Long): Triple<Int, Int, Int>? = Arena.ofConfined().use { arena ->
        val himc = mhImmGetContext.invokeExact(hwnd) as Long
        if (himc == 0L) return null
        try {
            // CANDIDATEFORM: DWORD dwIndex (0), DWORD dwStyle (4), POINT ptCurrentPos (8, 12), RECT rcArea (16..28) = 32 bytes
            val cand = arena.allocate(32L, 4L)
            val ok = (mhImmGetCandidateWindow.invokeExact(himc, 0, cand) as Int) != 0
            if (!ok) return null
            Triple(
                cand.get(ValueLayout.JAVA_INT, 4L),
                cand.get(ValueLayout.JAVA_INT, 8L),
                cand.get(ValueLayout.JAVA_INT, 12L),
            )
        } finally {
            val ignored = mhImmReleaseContext.invokeExact(hwnd, himc) as Int
            if (ignored < 0) error("ImmReleaseContext failed")
        }
    }

    /**
     * Returns `[workWidth, workHeight, maxTrackWidth, maxTrackHeight, workOffsetX, workOffsetY]`
     * for the primary monitor, where `workOffset = rcWork.topLeft - rcMonitor.topLeft`.
     */
    fun primaryWorkAreaAndMaxTrack(): IntArray = Arena.ofConfined().use { arena ->
        val hmon = mhMonitorFromPoint.invokeExact(0L, 1 /* MONITOR_DEFAULTTOPRIMARY */) as Long
        val mi = arena.allocate(40L, 4L)
        mi.set(ValueLayout.JAVA_INT, 0L, 40)
        val ok = (mhGetMonitorInfoW.invokeExact(hmon, mi) as Int) != 0
        val monLeft = if (ok) mi.get(ValueLayout.JAVA_INT, 4L) else 0
        val monTop = if (ok) mi.get(ValueLayout.JAVA_INT, 8L) else 0
        val workLeft = if (ok) mi.get(ValueLayout.JAVA_INT, 20L) else 0
        val workTop = if (ok) mi.get(ValueLayout.JAVA_INT, 24L) else 0
        val workW = if (ok) mi.get(ValueLayout.JAVA_INT, 28L) - workLeft else 1280
        val workH = if (ok) mi.get(ValueLayout.JAVA_INT, 32L) - workTop else 720
        val maxTrackW = (mhGetSystemMetrics.invokeExact(59 /* SM_CXMAXTRACK */) as Int).coerceAtLeast(workW)
        val maxTrackH = (mhGetSystemMetrics.invokeExact(60 /* SM_CYMAXTRACK */) as Int).coerceAtLeast(workH)
        intArrayOf(workW, workH, maxTrackW, maxTrackH, workLeft - monLeft, workTop - monTop)
    }

    fun getWindowText(hwnd: Long): String = Arena.ofConfined().use { arena ->
        val buf = arena.allocate(512L, 2L)
        val len = mhGetWindowTextW.invokeExact(hwnd, buf, 256) as Int
        if (len <= 0) return ""
        val bytes = ByteArray(len * 2)
        MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0L, bytes, 0, bytes.size)
        String(bytes, StandardCharsets.UTF_16LE)
    }

    fun getWindowIcon(hwnd: Long, big: Boolean = true): Long = sendMessage(hwnd, WM_GETICON, if (big) 1L /* ICON_BIG */ else 0L /* ICON_SMALL */, 0L)

    /** Whether [hicon] is a live icon: GetIconInfo answers for it (the bitmap copies it hands back are deleted). */
    fun isIconAlive(hicon: Long): Boolean = Arena.ofConfined().use { arena ->
        val info = arena.allocate(32L) // ICONINFO: fIcon, xHotspot, yHotspot, padding, hbmMask at 16, hbmColor at 24
        val ok = (mhGetIconInfo.invokeExact(hicon, info) as Int) != 0
        if (ok) {
            for (offset in longArrayOf(16L, 24L)) {
                val bitmap = info.get(ValueLayout.JAVA_LONG, offset)
                if (bitmap != 0L) mhDeleteObject.invokeExact(bitmap) as Int
            }
        }
        ok
    }

    /** This process's USER objects (`GR_USEROBJECTS`), or GDI objects (`GR_GDIOBJECTS`) for `user = false`. */
    fun guiObjects(user: Boolean): Int = mhGetGuiResources.invokeExact(-1L /* GetCurrentProcess() */, if (user) 1 else 0) as Int

    fun isDarkTitleBarEnabled(hwnd: Long): Boolean = Arena.ofConfined().use { arena ->
        val out = arena.allocate(ValueLayout.JAVA_INT)
        var hr = mhDwmGetWindowAttribute.invokeExact(hwnd, 20, out, 4) as Int
        if (hr != 0) {
            hr = mhDwmGetWindowAttribute.invokeExact(hwnd, 19, out, 4) as Int
        }
        hr == 0 && out.get(ValueLayout.JAVA_INT, 0L) != 0
    }

    fun loadSystemCursor(idc: Long): Long = mhLoadCursorW.invokeExact(0L, idc) as Long
    fun getCurrentCursorHandle(): Long = mhGetCursor.invokeExact() as Long

    fun dwmFlush() {
        mhDwmFlush.invokeExact() as Int
    }

    fun getDisplayRefreshRateHz(): Int = Arena.ofConfined().use { arena ->
        val devMode = arena.allocate(220L, 4L)
        devMode.set(ValueLayout.JAVA_SHORT, 68L, 220.toShort())
        val ok = mhEnumDisplaySettingsW.invokeExact(MemorySegment.NULL, -1, devMode) as Int
        if (ok == 0) return 60
        val hz = devMode.get(ValueLayout.JAVA_INT, 184L)
        if (hz > 0) hz else 60
    }

    fun captureClient(hwnd: Long): CapturedFrame? = Arena.ofConfined().use { arena ->
        val outW = arena.allocate(ValueLayout.JAVA_INT)
        val outH = arena.allocate(ValueLayout.JAVA_INT)
        mhCaptureClient.invokeExact(hwnd, MemorySegment.NULL, 0, outW, outH) as Int
        val w = outW.get(ValueLayout.JAVA_INT, 0L)
        val h = outH.get(ValueLayout.JAVA_INT, 0L)
        if (w <= 0 || h <= 0) return null

        val bytes = w * h * 4
        val buf = arena.allocate(bytes.toLong())
        val res = mhCaptureClient.invokeExact(hwnd, buf, bytes, outW, outH) as Int
        if (res != 0) return null
        val arr = ByteArray(bytes)
        MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0L, arr, 0, bytes)
        CapturedFrame(w, h, arr)
    }
}
