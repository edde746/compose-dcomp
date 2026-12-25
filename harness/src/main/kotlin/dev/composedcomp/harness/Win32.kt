package dev.composedcomp.harness

import kotlinx.coroutines.delay
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

internal data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** User32/DWM/IMM32/D3D12 calls the checks use to inject input and to read the OS's own view of the window. */
internal object Win32 {
    private val linker = Linker.nativeLinker()
    private val user32 = SymbolLookup.libraryLookup("user32.dll", Arena.global())
    private val dwmapi = SymbolLookup.libraryLookup("dwmapi.dll", Arena.global())
    private val imm32 = SymbolLookup.libraryLookup("imm32.dll", Arena.global())

    private val int get() = ValueLayout.JAVA_INT
    private val long get() = ValueLayout.JAVA_LONG
    private val pointer get() = ValueLayout.ADDRESS

    private val postMessageW = user32.bind("PostMessageW", int, long, int, long, long)
    private val sendMessageW = user32.bind("SendMessageW", long, long, int, long, long)
    private val moveWindow = user32.bind("MoveWindow", int, long, int, int, int, int, int)
    private val enumDisplaySettingsW = user32.bind("EnumDisplaySettingsW", int, pointer, int, pointer)
    private val getWindowLongPtrW = user32.bind("GetWindowLongPtrW", long, long, int)
    private val isIconic = user32.bind("IsIconic", int, long)
    private val isZoomed = user32.bind("IsZoomed", int, long)
    private val isWindowVisible = user32.bind("IsWindowVisible", int, long)
    private val getWindowRect = user32.bind("GetWindowRect", int, long, pointer)
    private val getClientRect = user32.bind("GetClientRect", int, long, pointer)
    private val getWindowPlacement = user32.bind("GetWindowPlacement", int, long, pointer)
    private val monitorFromPoint = user32.bind("MonitorFromPoint", long, long, int)
    private val windowFromPoint = user32.bind("WindowFromPoint", long, long)
    private val getMonitorInfoW = user32.bind("GetMonitorInfoW", int, long, pointer)
    private val getSystemMetrics = user32.bind("GetSystemMetrics", int, int)
    private val getWindowTextW = user32.bind("GetWindowTextW", int, long, pointer, int)
    private val loadCursorW = user32.bind("LoadCursorW", long, long, long)
    private val getCursor = user32.bind("GetCursor", long)
    private val setCursorPos = user32.bind("SetCursorPos", int, int, int)
    private val getCursorPos = user32.bind("GetCursorPos", int, pointer)
    private val sendInput = user32.bind("SendInput", int, int, pointer, int)
    private val getWindowThreadProcessId = user32.bind("GetWindowThreadProcessId", int, long, pointer)
    private val getGuiResources = user32.bind("GetGuiResources", int, long, int)
    private val getIconInfo = user32.bind("GetIconInfo", int, long, pointer)
    private val deleteObject =
        SymbolLookup.libraryLookup("gdi32.dll", Arena.global()).bind("DeleteObject", int, long)
    private val ntQuerySystemInformation =
        SymbolLookup.libraryLookup("ntdll.dll", Arena.global()).bind("NtQuerySystemInformation", int, int, pointer, int, pointer)
    private val getKeyboardState = user32.bind("GetKeyboardState", int, pointer)
    private val setKeyboardState = user32.bind("SetKeyboardState", int, pointer)
    private val initializeTouchInjection = user32.bind("InitializeTouchInjection", int, int, int)
    private val lastErrorLayout = Linker.Option.captureStateLayout()
    private val injectTouchInput = linker.downcallHandle(
        user32.find("InjectTouchInput").orElseThrow(),
        FunctionDescriptor.of(int, int, pointer),
        Linker.Option.captureCallState("GetLastError"),
    )
    private val setWindowPos = user32.bind("SetWindowPos", int, long, long, int, int, int, int, int)
    private val createWindowExW =
        user32.bind("CreateWindowExW", long, int, pointer, pointer, int, int, int, int, int, long, long, long, long)
    private val getMessageW = user32.bind("GetMessageW", int, pointer, long, int, int)
    private val dispatchMessageW = user32.bind("DispatchMessageW", long, pointer)
    private val dwmFlush = dwmapi.bind("DwmFlush", int)
    private val dwmSetWindowAttribute = dwmapi.bind("DwmSetWindowAttribute", int, long, int, pointer, int)
    private val dwmGetWindowAttribute = dwmapi.bind("DwmGetWindowAttribute", int, long, int, pointer, int)
    private val immGetContext = imm32.bind("ImmGetContext", long, long)
    private val immReleaseContext = imm32.bind("ImmReleaseContext", int, long, long)
    private val immGetCompositionWindow = imm32.bind("ImmGetCompositionWindow", int, long, pointer)

    const val WM_CLOSE = 0x0010
    const val WM_ENDSESSION = 0x0016
    const val WM_SETCURSOR = 0x0020
    const val WM_GETICON = 0x007F
    const val WM_KEYDOWN = 0x0100
    const val WM_KEYUP = 0x0101
    const val WM_CHAR = 0x0102
    const val WM_SYSCHAR = 0x0106
    const val WM_IME_ENDCOMPOSITION = 0x010E
    const val WM_IME_COMPOSITION = 0x010F
    const val WM_MOUSEMOVE = 0x0200
    const val WM_LBUTTONDOWN = 0x0201
    const val WM_LBUTTONUP = 0x0202
    const val WM_SYSCOMMAND = 0x0112
    const val WM_MOUSELEAVE = 0x02A3
    const val WM_MOUSEWHEEL = 0x020A
    const val WM_IME_CHAR = 0x0286
    const val WM_DPICHANGED = 0x02E0
    const val WS_CAPTION = 0x00C00000L
    const val WS_EX_TOPMOST = 0x00000008L
    const val IDC_HAND = 32649L
    const val IDC_SIZEWE = 32644L

    fun makeLParam(low: Int, high: Int): Long = (low and 0xFFFF).toLong() or ((high and 0xFFFF).toLong() shl 16)

    fun postMessage(hwnd: Long, msg: Int, wParam: Long, lParam: Long) {
        val ok = postMessageW.invokeExact(hwnd, msg, wParam, lParam) as Int
        check(ok != 0) { "PostMessageW(0x${msg.toString(16)}) failed" }
    }

    fun sendMessage(hwnd: Long, msg: Int, wParam: Long, lParam: Long): Long =
        sendMessageW.invokeExact(hwnd, msg, wParam, lParam) as Long

    fun postClick(hwnd: Long, x: Int, y: Int) {
        val lp = makeLParam(x, y)
        postMessage(hwnd, WM_MOUSEMOVE, 0L, lp)
        postMessage(hwnd, WM_LBUTTONDOWN, 1L, lp)
        postMessage(hwnd, WM_LBUTTONUP, 0L, lp)
    }

    fun postKeyTap(hwnd: Long, vk: Int) {
        postMessage(hwnd, WM_KEYDOWN, vk.toLong(), 0x00000001L)
        postMessage(hwnd, WM_KEYUP, vk.toLong(), 0xC0000001L)
    }

    fun postText(hwnd: Long, text: String) = text.forEach { postMessage(hwnd, WM_CHAR, it.code.toLong(), 1L) }

    /** Sends a key press while the UI thread's keyboard state has Ctrl held. */
    fun sendCtrlKey(hwnd: Long, vk: Int): Unit = Arena.ofConfined().use { arena ->
        val original = arena.allocate(256L)
        val held = arena.allocate(256L)
        requireOk("GetKeyboardState", getKeyboardState.invokeExact(original) as Int)
        MemorySegment.copy(original, 0L, held, 0L, 256L)
        held.set(ValueLayout.JAVA_BYTE, 0x11L, 0x80.toByte())
        held.set(ValueLayout.JAVA_BYTE, 0xA2L, 0x80.toByte())
        requireOk("SetKeyboardState", setKeyboardState.invokeExact(held) as Int)
        try {
            sendMessage(hwnd, WM_KEYDOWN, vk.toLong(), 0x00000001L)
            sendMessage(hwnd, WM_KEYUP, vk.toLong(), 0xC0000001L)
        } finally {
            requireOk("SetKeyboardState", setKeyboardState.invokeExact(original) as Int)
        }
    }

    fun postWheel(hwnd: Long, screenX: Int, screenY: Int, delta: Int) =
        postMessage(hwnd, WM_MOUSEWHEEL, (delta and 0xFFFF).toLong() shl 16, makeLParam(screenX, screenY))

    fun sendDpiChanged(hwnd: Long, dpi: Int, suggested: Bounds): Unit = Arena.ofConfined().use { arena ->
        val rect = arena.allocate(16L, 4L)
        intArrayOf(suggested.left, suggested.top, suggested.right, suggested.bottom)
            .forEachIndexed { i, v -> rect.setAtIndex(int, i.toLong(), v) }
        sendMessage(hwnd, WM_DPICHANGED, makeLParam(dpi, dpi), rect.address())
    }

    fun moveWindow(hwnd: Long, x: Int, y: Int, width: Int, height: Int) =
        requireOk("MoveWindow", moveWindow.invokeExact(hwnd, x, y, width, height, 1) as Int)

    fun windowStyle(hwnd: Long): Long = getWindowLongPtrW.invokeExact(hwnd, -16) as Long
    fun windowExStyle(hwnd: Long): Long = getWindowLongPtrW.invokeExact(hwnd, -20) as Long
    fun isIconic(hwnd: Long): Boolean = (isIconic.invokeExact(hwnd) as Int) != 0
    fun isZoomed(hwnd: Long): Boolean = (isZoomed.invokeExact(hwnd) as Int) != 0
    fun isVisible(hwnd: Long): Boolean = (isWindowVisible.invokeExact(hwnd) as Int) != 0

    fun windowRect(hwnd: Long): Bounds = Arena.ofConfined().use { arena ->
        val rect = arena.allocate(16L, 4L)
        requireOk("GetWindowRect", getWindowRect.invokeExact(hwnd, rect) as Int)
        rect.bounds(0L)
    }

    fun clientRect(hwnd: Long): Bounds = Arena.ofConfined().use { arena ->
        val rect = arena.allocate(16L, 4L)
        requireOk("GetClientRect", getClientRect.invokeExact(hwnd, rect) as Int)
        rect.bounds(0L)
    }

    /** `WINDOWPLACEMENT.rcNormalPosition`: what the window returns to when it is restored. */
    fun normalPosition(hwnd: Long): Bounds = Arena.ofConfined().use { arena ->
        val placement = arena.allocate(44L, 4L)
        placement.set(int, 0L, 44)
        requireOk("GetWindowPlacement", getWindowPlacement.invokeExact(hwnd, placement) as Int)
        placement.bounds(28L)
    }

    class Monitor(val full: Bounds, val work: Bounds)

    fun primaryMonitor(): Monitor = Arena.ofConfined().use { arena ->
        val monitor = monitorFromPoint.invokeExact(0L, 1 /* MONITOR_DEFAULTTOPRIMARY */) as Long
        val info = arena.allocate(40L, 4L)
        info.set(int, 0L, 40)
        requireOk("GetMonitorInfoW", getMonitorInfoW.invokeExact(monitor, info) as Int)
        Monitor(full = info.bounds(4L), work = info.bounds(20L))
    }

    fun systemMetric(index: Int): Int = getSystemMetrics.invokeExact(index) as Int

    fun windowText(hwnd: Long): String = Arena.ofConfined().use { arena ->
        val buffer = arena.allocate(512L, 2L)
        val length = getWindowTextW.invokeExact(hwnd, buffer, 256) as Int
        String(buffer.asSlice(0L, length * 2L).toArray(ValueLayout.JAVA_BYTE), Charsets.UTF_16LE)
    }

    fun windowIcon(hwnd: Long, big: Boolean): Long =
        sendMessage(hwnd, WM_GETICON, if (big) 1L /* ICON_BIG */ else 0L /* ICON_SMALL */, 0L)

    fun isIconAlive(icon: Long): Boolean = Arena.ofConfined().use { arena ->
        val info = arena.allocate(32L, 8L)
        val alive = (getIconInfo.invokeExact(icon, info) as Int) != 0
        if (alive) {
            // ICONINFO.hbmMask and hbmColor are copies the caller owns.
            for (offset in longArrayOf(16L, 24L)) {
                val bitmap = info.get(long, offset)
                if (bitmap != 0L) requireOk("DeleteObject", deleteObject.invokeExact(bitmap) as Int)
            }
        }
        alive
    }

    /** This process's USER objects, or its GDI objects. */
    fun guiObjects(user: Boolean): Int =
        getGuiResources.invokeExact(-1L /* GetCurrentProcess() */, if (user) 1 else 0) as Int

    fun setCursorPos(x: Int, y: Int) = requireOk("SetCursorPos", setCursorPos.invokeExact(x, y) as Int)

    fun cursorPos(): Pair<Int, Int> = Arena.ofConfined().use { arena ->
        val point = arena.allocate(8L, 4L)
        requireOk("GetCursorPos", getCursorPos.invokeExact(point) as Int)
        point.get(int, 0L) to point.get(int, 4L)
    }

    const val MOUSE_LEFT_DOWN = 0x0002
    const val MOUSE_LEFT_UP = 0x0004

    /** Real mouse button changes (`MOUSEEVENTF_`) at the cursor, in one `SendInput`. */
    fun sendMouse(vararg flags: Int) = Arena.ofConfined().use { arena ->
        // INPUTs of 40 bytes: type (INPUT_MOUSE = 0) at 0, MOUSEINPUT.dwFlags at 20.
        val inputs = arena.allocate(40L * flags.size, 8L)
        flags.forEachIndexed { i, flag -> inputs.set(int, 40L * i + 20L, flag) }
        check((sendInput.invokeExact(flags.size, inputs, 40) as Int) == flags.size) { "SendInput failed" }
    }

    /** A real left press and release at the cursor, as a quick user's click is. */
    fun sendLeftClick() = sendMouse(MOUSE_LEFT_DOWN, MOUSE_LEFT_UP)

    fun windowThreadId(hwnd: Long): Int = getWindowThreadProcessId.invokeExact(hwnd, MemorySegment.NULL) as Int

    /** A thread's context switches so far, from `SYSTEM_PROCESS_INFORMATION`. */
    fun threadContextSwitches(threadId: Int): Long = Arena.ofConfined().use { arena ->
        val needed = arena.allocate(int)
        var size = 1 shl 20
        var info: MemorySegment
        while (true) {
            info = arena.allocate(size.toLong(), 16L)
            val status = ntQuerySystemInformation.invokeExact(5 /* SystemProcessInformation */, info, size, needed) as Int
            if (status == 0) break
            check(status == 0xC0000004.toInt() /* STATUS_INFO_LENGTH_MISMATCH */) {
                "NtQuerySystemInformation failed: 0x${status.toUInt().toString(16)}"
            }
            size = maxOf(size * 2, needed.get(int, 0L) + 65_536)
        }
        val processId = ProcessHandle.current().pid()
        var process = 0L
        while (info.get(long, process + 0x50L) != processId) {
            val next = info.get(int, process).toUInt().toLong()
            check(next != 0L) { "Process $processId is not listed" }
            process += next
        }
        val thread = (0 until info.get(int, process + 4L)).map { process + 0x100L + it * 0x50L }
            .firstOrNull { info.get(long, it + 0x30L) == threadId.toLong() }
        checkNotNull(thread) { "Thread $threadId is not listed" }
        info.get(int, thread + 0x40L).toUInt().toLong()
    }

    fun isDarkTitleBar(hwnd: Long): Boolean = Arena.ofConfined().use { arena ->
        val out = arena.allocate(int)
        val hr = dwmGetWindowAttribute.invokeExact(hwnd, 20 /* DWMWA_USE_IMMERSIVE_DARK_MODE */, out, 4) as Int
        check(hr == 0) { "DwmGetWindowAttribute failed: 0x${hr.toUInt().toString(16)}" }
        out.get(int, 0L) != 0
    }

    /** Without this the window fades in, and captures show it translucent. */
    fun disableTransitions(hwnd: Long): Unit = Arena.ofConfined().use { arena ->
        val enabled = arena.allocateFrom(int, 1)
        val hr = dwmSetWindowAttribute.invokeExact(hwnd, 3 /* DWMWA_TRANSITIONS_FORCEDISABLED */, enabled, 4) as Int
        check(hr == 0) { "DwmSetWindowAttribute failed: 0x${hr.toUInt().toString(16)}" }
    }

    /** An opaque black window. It has its own thread because window calls from other threads need it to pump messages. */
    private val backdrop: Long by lazy {
        val created = CompletableFuture<Long>()
        thread(isDaemon = true, name = "harness-backdrop") {
            val arena = Arena.global()
            val hwnd = createWindowExW.invokeExact(
                0x08000080 /* WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW */,
                arena.allocateFrom("STATIC", Charsets.UTF_16LE),
                MemorySegment.NULL,
                0x80000004.toInt() /* WS_POPUP | SS_BLACKRECT */,
                0, 0, 1, 1, 0L, 0L, 0L, 0L,
            ) as Long
            created.complete(hwnd)
            val message = arena.allocate(48L, 8L)
            while ((getMessageW.invokeExact(message, 0L, 0, 0) as Int) > 0) {
                val ignored = dispatchMessageW.invokeExact(message) as Long
            }
        }
        created.get().also { check(it != 0L) { "Could not create the backdrop window" } }
    }

    /**
     * Raises the window above everything else and puts the backdrop right behind it, so a capture never contains other
     * applications' windows.
     */
    fun isolateForCapture(hwnd: Long) {
        val rect = windowRect(hwnd)
        requireOk("SetWindowPos", setWindowPos.invokeExact(hwnd, -1L /* HWND_TOPMOST */, 0, 0, 0, 0, 0x13 /* NOSIZE | NOMOVE | NOACTIVATE */) as Int)
        requireOk(
            "SetWindowPos",
            setWindowPos.invokeExact(
                backdrop, hwnd, rect.left, rect.top, rect.width, rect.height, 0x50, /* SHOWWINDOW | NOACTIVATE */
            ) as Int,
        )
    }

    fun hideBackdrop() =
        requireOk("SetWindowPos", setWindowPos.invokeExact(backdrop, 0L, 0, 0, 0, 0, 0x97 /* HIDEWINDOW | NOACTIVATE | NOZORDER | NOMOVE | NOSIZE */) as Int)

    /** The window that receives input at a screen position. */
    fun windowAt(x: Int, y: Int): Long =
        windowFromPoint.invokeExact((y.toLong() shl 32) or (x.toLong() and 0xFFFFFFFFL)) as Long

    fun systemCursor(id: Long): Long = loadCursorW.invokeExact(0L, id) as Long

    /**
     * The cursor the window picks when the pointer moves to a client position. Both messages are sent, not posted: the
     * real mouse is elsewhere, so Windows queues a leave message right after the move, and that resets the cursor.
     */
    fun cursorAt(hwnd: Long, x: Int, y: Int): Long {
        sendMessage(hwnd, WM_MOUSEMOVE, 0L, makeLParam(x, y))
        sendMessage(hwnd, WM_SETCURSOR, hwnd, 0x02000001L)
        return getCursor.invokeExact() as Long
    }

    fun dwmFlush() {
        val hr = dwmFlush.invokeExact() as Int
        check(hr == 0) { "DwmFlush failed: 0x${hr.toUInt().toString(16)}" }
    }

    fun displayHz(): Int = Arena.ofConfined().use { arena ->
        val mode = arena.allocate(220L, 4L)
        mode.set(ValueLayout.JAVA_SHORT, 68L, 220.toShort())
        requireOk("EnumDisplaySettingsW", enumDisplaySettingsW.invokeExact(MemorySegment.NULL, -1, mode) as Int)
        // 0 and 1 mean "the hardware default".
        mode.get(int, 184L).let { if (it > 1) it else 60 }
    }

    fun hasImeContext(hwnd: Long): Boolean = withImeContext(hwnd) { true } ?: false

    /** `COMPOSITIONFORM.ptCurrentPos`, or null without an associated context or a position. */
    fun imeCompositionPos(hwnd: Long): Pair<Int, Int>? = withImeContext(hwnd) { context ->
        Arena.ofConfined().use { arena ->
            val form = arena.allocate(28L, 4L)
            val ok = immGetCompositionWindow.invokeExact(context, form) as Int
            if (ok == 0 || form.get(int, 0L) == 0) null else form.get(int, 4L) to form.get(int, 8L)
        }
    }

    private fun <T> withImeContext(hwnd: Long, block: (Long) -> T): T? {
        val context = immGetContext.invokeExact(hwnd) as Long
        if (context == 0L) return null
        try {
            return block(context)
        } finally {
            requireOk("ImmReleaseContext", immReleaseContext.invokeExact(hwnd, context) as Int)
        }
    }

    const val TOUCH_DOWN = 0x10006 // DOWN | INRANGE | INCONTACT
    const val TOUCH_UPDATE = 0x20006
    const val TOUCH_UP = 0x40000
    const val TOUCH_CANCEL = 0x48000 // UP | CANCELED

    /** One finger at a screen position; [flags] is one of the `TOUCH_` constants. */
    class Contact(val flags: Int, val x: Int, val y: Int)

    fun initializeTouch(maxContacts: Int): Boolean =
        (initializeTouchInjection.invokeExact(maxContacts, 3 /* TOUCH_FEEDBACK_NONE */) as Int) != 0

    /** Injects one frame of touch input and returns the Windows error code, 0 on success. */
    suspend fun injectTouch(frame: List<Contact>): Int {
        while (true) {
            val error = tryInjectTouch(frame)
            // Two frames within 0.1 ms: Windows asks for the same frame again.
            if (error != 21 /* ERROR_NOT_READY */) return error
            delay(1L)
        }
    }

    private fun tryInjectTouch(frame: List<Contact>): Int = Arena.ofConfined().use { arena ->
        // POINTER_TOUCH_INFO: POINTER_INFO (96 bytes), touchFlags, touchMask, rcContact, rcContactRaw, orientation, pressure
        val contacts = arena.allocate(144L * frame.size, 8L)
        frame.forEachIndexed { i, contact ->
            val c = contacts.asSlice(144L * i, 144L)
            c.set(int, 0L, 2 /* PT_TOUCH */)
            c.set(int, 4L, i)
            c.set(int, 12L, contact.flags)
            c.set(int, 32L, contact.x)
            c.set(int, 36L, contact.y)
            c.set(int, 100L, 7 /* CONTACTAREA | ORIENTATION | PRESSURE */)
            c.set(int, 104L, contact.x - 2)
            c.set(int, 108L, contact.y - 2)
            c.set(int, 112L, contact.x + 2)
            c.set(int, 116L, contact.y + 2)
            c.set(int, 136L, 90)
            c.set(int, 140L, 512)
        }
        val callState = arena.allocate(lastErrorLayout)
        val ok = injectTouchInput.invokeExact(callState, frame.size, contacts) as Int
        if (ok != 0) 0 else callState.get(int, 0L)
    }

    /** `ID3D12Device5::RemoveDevice`: puts the device into the removed state exactly as a TDR would. */
    fun removeDevice(device: Long): Unit = Arena.ofConfined().use { arena ->
        // {8b4f173b-2fea-4b80-8f58-4307191ab95d}
        val iid = arena.allocate(16L, 4L)
        iid.set(int, 0L, 0x8b4f173b.toInt())
        iid.set(ValueLayout.JAVA_SHORT, 4L, 0x2fea.toShort())
        iid.set(ValueLayout.JAVA_SHORT, 6L, 0x4b80.toShort())
        byteArrayOf(0x8f.toByte(), 0x58, 0x43, 0x07, 0x19, 0x1a, 0xb9.toByte(), 0x5d)
            .forEachIndexed { i, b -> iid.set(ValueLayout.JAVA_BYTE, 8L + i, b) }
        val out = arena.allocate(long)
        val hr = comMethod(device, 0, int, long, pointer, pointer).invokeExact(device, iid, out) as Int
        check(hr == 0) { "ID3D12Device5 is not supported: 0x${hr.toUInt().toString(16)}" }
        val device5 = out.get(long, 0L)
        comMethod(device5, 58, null, long).invokeExact(device5)
        val refs = comMethod(device5, 2, int, long).invokeExact(device5) as Int
        check(refs >= 0)
    }

    fun comAddRef(instance: Long): Int = comMethod(instance, 1, int, long).invokeExact(instance) as Int

    fun comRelease(instance: Long): Int = comMethod(instance, 2, int, long).invokeExact(instance) as Int

    /** The buffer size from `IDXGISwapChain1::GetDesc1`. */
    fun swapChainSize(swapChain: Long): Pair<Int, Int> = Arena.ofConfined().use { arena ->
        val desc = arena.allocate(48L, 4L)
        val hr = comMethod(swapChain, 18, int, long, pointer).invokeExact(swapChain, desc) as Int
        check(hr == 0) { "GetDesc1 failed: 0x${hr.toUInt().toString(16)}" }
        desc.get(int, 0L) to desc.get(int, 4L)
    }

    /** Binds another user32 function. */
    fun user32(name: String, result: MemoryLayout?, vararg args: MemoryLayout): MethodHandle = user32.bind(name, result, *args)

    private fun comMethod(instance: Long, slot: Int, result: MemoryLayout?, vararg args: MemoryLayout): MethodHandle {
        val vtable = MemorySegment.ofAddress(instance).reinterpret(8L).get(long, 0L)
        val function = MemorySegment.ofAddress(vtable + slot * 8L).reinterpret(8L).get(long, 0L)
        return linker.downcallHandle(MemorySegment.ofAddress(function), descriptor(result, *args))
    }

    private fun SymbolLookup.bind(name: String, result: MemoryLayout?, vararg args: MemoryLayout): MethodHandle =
        linker.downcallHandle(find(name).orElseThrow(), descriptor(result, *args))

    private fun descriptor(result: MemoryLayout?, vararg args: MemoryLayout): FunctionDescriptor =
        if (result == null) FunctionDescriptor.ofVoid(*args) else FunctionDescriptor.of(result, *args)

    private fun MemorySegment.bounds(offset: Long): Bounds =
        Bounds(get(int, offset), get(int, offset + 4L), get(int, offset + 8L), get(int, offset + 12L))

    private fun requireOk(call: String, result: Int) = check(result != 0) { "$call failed" }
}
