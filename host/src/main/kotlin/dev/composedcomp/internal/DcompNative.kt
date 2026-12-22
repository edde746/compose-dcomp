package dev.composedcomp.internal

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

internal object DcompAbi {
    const val ABI_VERSION: Int = 6

    const val OK: Int = 0
    const val ERR_INVALID_ARG: Int = 1
    const val ERR_ABI_MISMATCH: Int = 2
    const val ERR_WIN32: Int = 3
    const val ERR_D3D12: Int = 4
    const val ERR_DXGI: Int = 5
    const val ERR_DCOMP: Int = 6
    const val ERR_DEVICE_LOST: Int = 7
    const val ERR_OUT_OF_MEMORY: Int = 8
    const val ERR_BUFFER_TOO_SMALL: Int = 9
    const val ERR_NOT_FOUND: Int = 10
    const val ERR_DISCONNECTED: Int = 11

    const val INIT_FLAG_DEBUG_LAYER: Int = 0x1
    const val INIT_FLAG_PREFER_WARP: Int = 0x2

    const val MOD_SHIFT: Int = 0x0001
    const val MOD_CTRL: Int = 0x0002
    const val MOD_ALT: Int = 0x0004
    const val MOD_META: Int = 0x0008
    const val MOD_ALT_GRAPH: Int = 0x0010
    const val MOD_CAPS_LOCK: Int = 0x0020
    const val MOD_NUM_LOCK: Int = 0x0040
    const val MOD_SCROLL_LOCK: Int = 0x0080

    const val BTN_PRIMARY: Int = 0x0001
    const val BTN_SECONDARY: Int = 0x0002
    const val BTN_TERTIARY: Int = 0x0004
    const val BTN_BACK: Int = 0x0008
    const val BTN_FORWARD: Int = 0x0010

    const val MOUSE_BUTTON_PRIMARY: Int = 0
    const val MOUSE_BUTTON_SECONDARY: Int = 1
    const val MOUSE_BUTTON_TERTIARY: Int = 2
    const val MOUSE_BUTTON_BACK: Int = 3
    const val MOUSE_BUTTON_FORWARD: Int = 4

    const val PLACEMENT_NORMAL: Int = 0
    const val PLACEMENT_MINIMIZED: Int = 1
    const val PLACEMENT_MAXIMIZED: Int = 2
    const val PLACEMENT_FULLSCREEN: Int = 3

    const val EVENT_CLOSE_REQUESTED: Int = 1
    const val EVENT_RESIZED: Int = 2
    const val EVENT_DPI_CHANGED: Int = 3
    const val EVENT_FOCUS_CHANGED: Int = 4
    const val EVENT_STATE_CHANGED: Int = 5
    const val EVENT_THEME_CHANGED: Int = 6
    const val EVENT_DECORATION_CHANGED: Int = 7
    const val EVENT_MOUSE_MOVE: Int = 10
    const val EVENT_MOUSE_LEAVE: Int = 11
    const val EVENT_MOUSE_BUTTON: Int = 12
    const val EVENT_MOUSE_WHEEL: Int = 13
    const val EVENT_KEY: Int = 14
    const val EVENT_CHAR: Int = 15
    const val EVENT_POINTER_TOUCH: Int = 16
    const val EVENT_POINTER_CANCEL: Int = 17
    const val EVENT_WAKE: Int = 20
    const val EVENT_SESSION_ENDING: Int = 23

    const val WHEEL_FLAG_PRECISE: Int = 0x0001

    const val DECORATION_CLIENT_SIDE: Int = 2

    const val SYSTEM_THEME_LIGHT: Int = 1
    const val SYSTEM_THEME_DARK: Int = 2

    const val ICON_SIZE_BOTH: Int = 0
    const val ICON_SIZE_SMALL: Int = 1
    const val ICON_SIZE_BIG: Int = 2

    const val IME_PURPOSE_NORMAL: Int = 0
    const val IME_PURPOSE_PASSWORD: Int = 1
    const val IME_PURPOSE_NUMBER: Int = 2
    const val IME_PURPOSE_EMAIL: Int = 3
    const val IME_PURPOSE_URL: Int = 4
    const val IME_PURPOSE_PHONE: Int = 5

    const val IME_FLAG_CLEAR_PREEDIT: Int = 0x0001
    const val IME_FLAG_DELETE_SURROUND: Int = 0x0002
    const val IME_FLAG_COMMIT: Int = 0x0004
    const val IME_FLAG_PREEDIT: Int = 0x0008
    const val IME_FLAG_PREEDIT_CURSOR: Int = 0x0010

    const val IME_STATE_ENABLED: Int = 0x0001
    const val IME_STATE_HAS_CURSOR_RECT: Int = 0x0002
    const val IME_STATE_HAS_SURROUNDING: Int = 0x0004
    const val IME_STATE_FROM_IME: Int = 0x0008

    const val RESIZE_EDGE_TOP: Int = 1
    const val RESIZE_EDGE_BOTTOM: Int = 2
    const val RESIZE_EDGE_LEFT: Int = 4
    const val RESIZE_EDGE_TOP_LEFT: Int = 5
    const val RESIZE_EDGE_BOTTOM_LEFT: Int = 6
    const val RESIZE_EDGE_RIGHT: Int = 8
    const val RESIZE_EDGE_TOP_RIGHT: Int = 9
    const val RESIZE_EDGE_BOTTOM_RIGHT: Int = 10

    const val PLANE_UNDERLAY: Int = 0
    const val PLANE_OVERLAY: Int = 1

    const val BACKEND_D3D12: Int = 0
    const val BACKEND_WL_EGL: Int = 1

    fun resultName(code: Int): String = when (code) {
        OK -> "DCOMP_OK"
        ERR_INVALID_ARG -> "DCOMP_ERR_INVALID_ARG"
        ERR_ABI_MISMATCH -> "DCOMP_ERR_ABI_MISMATCH"
        ERR_WIN32 -> "DCOMP_ERR_WIN32"
        ERR_D3D12 -> "DCOMP_ERR_D3D12"
        ERR_DXGI -> "DCOMP_ERR_DXGI"
        ERR_DCOMP -> "DCOMP_ERR_DCOMP"
        ERR_DEVICE_LOST -> "DCOMP_ERR_DEVICE_LOST"
        ERR_OUT_OF_MEMORY -> "DCOMP_ERR_OUT_OF_MEMORY"
        ERR_BUFFER_TOO_SMALL -> "DCOMP_ERR_BUFFER_TOO_SMALL"
        ERR_NOT_FOUND -> "DCOMP_ERR_NOT_FOUND"
        ERR_DISCONNECTED -> "DCOMP_ERR_DISCONNECTED"
        else -> "DCOMP_ERR($code)"
    }
}

internal data class NativeEventData(
    val type: Int,
    val modifiers: Int = 0,
    val buttonsMask: Int = 0,
    val i0: Int = 0,
    val i1: Int = 0,
    val i2: Int = 0,
    val i3: Int = 0,
    val flags: Int = 0,
    val f0: Float = 0f,
    val f1: Float = 0f,
    val f2: Float = 0f,
    val f3: Float = 0f,
    val timestampMs: Long = 0L,
    val reserved: Long = 0L,
)

internal data class NativeD3D12Handles(
    val bufferCount: Int,
    val dxgiFormat: Int,
    val isWarp: Boolean,
    val widthPx: Int,
    val heightPx: Int,
    val dpiScale: Float,
    val adapterPtr: Long,
    val devicePtr: Long,
    val commandQueuePtr: Long,
)

internal data class NativeGLHandles(
    val widthPx: Int,
    val heightPx: Int,
    val dpiScale: Float,
    val isSoftware: Boolean,
    val fboId: Int,
    val glFormat: Int,
    val stencilBits: Int,
    val sampleCount: Int,
    val wlDisplayPtr: Long,
    val wlSurfacePtr: Long,
    val eglContextPtr: Long,
    val getProcCtxPtr: Long,
    val getProcFnPtr: Long,
)

internal data class NativePlacement(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val mode: Int,
)

internal data class NativeImeUpdateData(
    val flags: Int,
    val sessionId: Long,
    val commitText: String,
    val preeditText: String,
    val deleteBeforeU16: Int,
    val deleteAfterU16: Int,
    val preeditCursorStart: Int,
    val preeditCursorEnd: Int,
)

internal data class NativeImeStateData(
    val enabled: Boolean,
    val sessionId: Long,
    val purpose: Int,
    val hasCursorRect: Boolean = false,
    val cursorXPx: Int = 0,
    val cursorYPx: Int = 0,
    val cursorWPx: Int = 1,
    val cursorHPx: Int = 20,
    val hasSurrounding: Boolean = false,
    val surroundingText: String = "",
    val surroundingCursor: Int = 0,
    val surroundingAnchor: Int = 0,
    val fromIme: Boolean = false,
)

/**
 * Sizes and field access for the C structs in `dcomp_host.h`. The offsets below are the only copy on the
 * JVM side; `DcompAbiTest` checks each of them against the header.
 */
internal object DcompStructs {
    const val EVENT_SIZE: Long = 64L
    const val WINDOW_PLACEMENT_SIZE: Long = 24L
    const val WINDOW_CONFIG_SIZE: Long = 56L
    const val D3D12_HANDLES_SIZE: Long = 56L
    const val GL_HANDLES_SIZE: Long = 80L
    const val IME_UPDATE_SIZE: Long = 64L
    const val IME_STATE_SIZE: Long = 56L

    fun readEvent(seg: MemorySegment): NativeEventData = NativeEventData(
        type = seg.get(ValueLayout.JAVA_INT, 0L),
        modifiers = seg.get(ValueLayout.JAVA_INT, 4L),
        buttonsMask = seg.get(ValueLayout.JAVA_INT, 8L),
        i0 = seg.get(ValueLayout.JAVA_INT, 12L),
        i1 = seg.get(ValueLayout.JAVA_INT, 16L),
        i2 = seg.get(ValueLayout.JAVA_INT, 20L),
        i3 = seg.get(ValueLayout.JAVA_INT, 24L),
        flags = seg.get(ValueLayout.JAVA_INT, 28L),
        f0 = seg.get(ValueLayout.JAVA_FLOAT, 32L),
        f1 = seg.get(ValueLayout.JAVA_FLOAT, 36L),
        f2 = seg.get(ValueLayout.JAVA_FLOAT, 40L),
        f3 = seg.get(ValueLayout.JAVA_FLOAT, 44L),
        timestampMs = seg.get(ValueLayout.JAVA_LONG, 48L),
        reserved = seg.get(ValueLayout.JAVA_LONG, 56L),
    )

    fun readPlacement(seg: MemorySegment): NativePlacement = NativePlacement(
        x = seg.get(ValueLayout.JAVA_INT, 4L),
        y = seg.get(ValueLayout.JAVA_INT, 8L),
        width = seg.get(ValueLayout.JAVA_INT, 12L),
        height = seg.get(ValueLayout.JAVA_INT, 16L),
        mode = seg.get(ValueLayout.JAVA_INT, 20L),
    )

    fun allocatePlacement(arena: Arena, placement: NativePlacement): MemorySegment {
        val seg = allocate(arena, WINDOW_PLACEMENT_SIZE)
        seg.set(ValueLayout.JAVA_INT, 4L, placement.x)
        seg.set(ValueLayout.JAVA_INT, 8L, placement.y)
        seg.set(ValueLayout.JAVA_INT, 12L, placement.width)
        seg.set(ValueLayout.JAVA_INT, 16L, placement.height)
        seg.set(ValueLayout.JAVA_INT, 20L, placement.mode)
        return seg
    }

    fun allocateWindowConfig(
        arena: Arena,
        widthDp: Int,
        heightDp: Int,
        x: Int,
        y: Int,
        resizable: Boolean,
        decorated: Boolean,
        darkTitlebar: Boolean,
        alwaysOnTop: Boolean,
        title: MemorySegment,
        initialPlacement: MemorySegment,
    ): MemorySegment {
        val seg = allocate(arena, WINDOW_CONFIG_SIZE)
        seg.set(ValueLayout.JAVA_INT, 4L, widthDp)
        seg.set(ValueLayout.JAVA_INT, 8L, heightDp)
        seg.set(ValueLayout.JAVA_INT, 12L, x)
        seg.set(ValueLayout.JAVA_INT, 16L, y)
        seg.set(ValueLayout.JAVA_INT, 20L, if (resizable) 1 else 0)
        seg.set(ValueLayout.JAVA_INT, 24L, if (decorated) 1 else 0)
        seg.set(ValueLayout.JAVA_INT, 28L, if (darkTitlebar) 1 else 0)
        seg.set(ValueLayout.JAVA_INT, 32L, if (alwaysOnTop) 1 else 0)
        seg.set(ValueLayout.ADDRESS, 40L, title)
        seg.set(ValueLayout.ADDRESS, 48L, initialPlacement)
        return seg
    }

    fun readD3D12Handles(seg: MemorySegment): NativeD3D12Handles = NativeD3D12Handles(
        bufferCount = seg.get(ValueLayout.JAVA_INT, 4L),
        dxgiFormat = seg.get(ValueLayout.JAVA_INT, 8L),
        isWarp = seg.get(ValueLayout.JAVA_INT, 12L) != 0,
        widthPx = seg.get(ValueLayout.JAVA_INT, 16L),
        heightPx = seg.get(ValueLayout.JAVA_INT, 20L),
        dpiScale = seg.get(ValueLayout.JAVA_FLOAT, 24L),
        adapterPtr = seg.get(ValueLayout.JAVA_LONG, 32L),
        devicePtr = seg.get(ValueLayout.JAVA_LONG, 40L),
        commandQueuePtr = seg.get(ValueLayout.JAVA_LONG, 48L),
    )

    fun readGLHandles(seg: MemorySegment): NativeGLHandles = NativeGLHandles(
        widthPx = seg.get(ValueLayout.JAVA_INT, 4L),
        heightPx = seg.get(ValueLayout.JAVA_INT, 8L),
        dpiScale = seg.get(ValueLayout.JAVA_FLOAT, 12L),
        isSoftware = seg.get(ValueLayout.JAVA_INT, 16L) != 0,
        fboId = seg.get(ValueLayout.JAVA_INT, 20L),
        glFormat = seg.get(ValueLayout.JAVA_INT, 24L),
        stencilBits = seg.get(ValueLayout.JAVA_INT, 28L),
        sampleCount = seg.get(ValueLayout.JAVA_INT, 32L),
        wlDisplayPtr = seg.get(ValueLayout.JAVA_LONG, 40L),
        wlSurfacePtr = seg.get(ValueLayout.JAVA_LONG, 48L),
        eglContextPtr = seg.get(ValueLayout.JAVA_LONG, 56L),
        getProcCtxPtr = seg.get(ValueLayout.JAVA_LONG, 64L),
        getProcFnPtr = seg.get(ValueLayout.JAVA_LONG, 72L),
    )

    fun readImeUpdate(seg: MemorySegment): NativeImeUpdateData = NativeImeUpdateData(
        flags = seg.get(ValueLayout.JAVA_INT, 4L),
        sessionId = seg.get(ValueLayout.JAVA_LONG, 8L),
        commitText = readUtf16(seg.get(ValueLayout.ADDRESS, 16L), seg.get(ValueLayout.JAVA_INT, 24L)),
        deleteBeforeU16 = seg.get(ValueLayout.JAVA_INT, 28L),
        preeditText = readUtf16(seg.get(ValueLayout.ADDRESS, 32L), seg.get(ValueLayout.JAVA_INT, 40L)),
        deleteAfterU16 = seg.get(ValueLayout.JAVA_INT, 44L),
        preeditCursorStart = seg.get(ValueLayout.JAVA_INT, 48L),
        preeditCursorEnd = seg.get(ValueLayout.JAVA_INT, 52L),
    )

    fun allocateImeState(arena: Arena, state: NativeImeStateData): MemorySegment {
        var flags = 0
        if (state.enabled) flags = flags or DcompAbi.IME_STATE_ENABLED
        if (state.hasCursorRect) flags = flags or DcompAbi.IME_STATE_HAS_CURSOR_RECT
        if (state.hasSurrounding) flags = flags or DcompAbi.IME_STATE_HAS_SURROUNDING
        if (state.fromIme) flags = flags or DcompAbi.IME_STATE_FROM_IME

        val seg = allocate(arena, IME_STATE_SIZE)
        seg.set(ValueLayout.JAVA_INT, 4L, flags)
        seg.set(ValueLayout.JAVA_LONG, 8L, state.sessionId)
        seg.set(ValueLayout.JAVA_INT, 16L, state.purpose)
        seg.set(ValueLayout.JAVA_INT, 20L, state.cursorXPx)
        seg.set(ValueLayout.JAVA_INT, 24L, state.cursorYPx)
        seg.set(ValueLayout.JAVA_INT, 28L, state.cursorWPx)
        seg.set(ValueLayout.JAVA_INT, 32L, state.cursorHPx)
        if (state.surroundingText.isNotEmpty()) {
            seg.set(ValueLayout.JAVA_INT, 36L, state.surroundingCursor)
            seg.set(ValueLayout.JAVA_INT, 40L, state.surroundingAnchor)
            seg.set(ValueLayout.JAVA_INT, 44L, state.surroundingText.length)
            seg.set(ValueLayout.ADDRESS, 48L, allocateUtf16(arena, state.surroundingText))
        }
        return seg
    }

    /** Zeroed struct with its leading `struct_size` field set. */
    fun allocate(arena: Arena, size: Long): MemorySegment {
        val seg = arena.allocate(size, 8L)
        seg.set(ValueLayout.JAVA_INT, 0L, size.toInt())
        return seg
    }

    fun allocateUtf16(arena: Arena, text: String): MemorySegment =
        arena.allocateFrom(text, StandardCharsets.UTF_16LE)

    fun readUtf16(ptr: MemorySegment, charCount: Int): String {
        if (charCount == 0) return ""
        return String(ptr.reinterpret(charCount * 2L).toArray(ValueLayout.JAVA_CHAR_UNALIGNED))
    }
}

internal class DcompNative internal constructor(private val lookup: SymbolLookup) {
    private val linker: Linker = Linker.nativeLinker()

    private fun lazyDowncall(name: String, desc: FunctionDescriptor): Lazy<MethodHandle> =
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            val sym = lookup.find(name).orElseThrow {
                UnsatisfiedLinkError("Symbol '$name' not found in native host library")
            }
            linker.downcallHandle(sym, desc)
        }

    // Binding lazily keeps ~50 hidden FFM stub classes off the startup path and leaves symbols that only the
    // other platform exports (prewarm, D3D12/GL handles, set_content_swapchain, open_uri, ...) unresolved.
    private val mhGetAbiVersion by lazyDowncall("dcomp_get_abi_version", FunctionDescriptor.of(ValueLayout.JAVA_INT))
    private val mhGlobalInit by lazyDowncall("dcomp_global_init", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhPrewarmD3D12Async by lazyDowncall("dcomp_prewarm_d3d12_async", FunctionDescriptor.of(ValueLayout.JAVA_INT))
    private val mhGlobalShutdown by lazyDowncall("dcomp_global_shutdown", FunctionDescriptor.ofVoid())
    private val mhReportLiveObjects by lazyDowncall("dcomp_report_live_objects", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhGetDebugErrorCount by lazyDowncall("dcomp_get_debug_error_count", FunctionDescriptor.of(ValueLayout.JAVA_INT))
    private val mhResetDebugErrorCount by lazyDowncall("dcomp_reset_debug_error_count", FunctionDescriptor.ofVoid())
    private val mhIsDxgiDebugAvailable by lazyDowncall("dcomp_is_dxgi_debug_available", FunctionDescriptor.of(ValueLayout.JAVA_INT))

    private val mhWindowCreate by lazyDowncall("dcomp_window_create", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhWindowDestroy by lazyDowncall("dcomp_window_destroy", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
    private val mhWindowShow by lazyDowncall("dcomp_window_show", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhWindowSetCallbacks by lazyDowncall(
        "dcomp_window_set_callbacks",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
    )
    private val mhWindowPollEvents by lazyDowncall("dcomp_window_poll_events", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhWindowWaitEvents by lazyDowncall(
        "dcomp_window_wait_events",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
    )
    private val mhWindowWake by lazyDowncall("dcomp_window_wake", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))

    private val mhGetBackendType by lazyDowncall("dcomp_window_get_backend_type", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhGetD3D12Handles by lazyDowncall("dcomp_window_get_d3d12_handles", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhGetGLHandles by lazyDowncall("dcomp_window_get_gl_handles", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhGetSkiaDevice by lazyDowncall("dcomp_window_get_skia_device", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS))
    private val mhGetBackbuffer by lazyDowncall("dcomp_window_get_backbuffer", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhGetCurrentBackbufferIndex by lazyDowncall("dcomp_window_get_current_backbuffer_index", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhPrepareBackbuffer by lazyDowncall("dcomp_window_prepare_backbuffer", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhResizeSwapchain by lazyDowncall("dcomp_window_resize_swapchain", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhPresentAndCommit by lazyDowncall("dcomp_window_present_and_commit", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhCommitVisuals by lazyDowncall("dcomp_window_commit_visuals", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhRecreateGraphics by lazyDowncall("dcomp_window_recreate_graphics", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhGetAdapterName by lazyDowncall("dcomp_window_get_adapter_name", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhIsDebugLayerActive by lazyDowncall("dcomp_window_is_debug_layer_active", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))

    private val mhPlaneCreate by lazyDowncall("dcomp_plane_create", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhPlaneDestroy by lazyDowncall("dcomp_plane_destroy", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
    private val mhPlaneSetSwapchain by lazyDowncall("dcomp_plane_set_content_swapchain", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG))
    private val mhPlaneSetContentSize by lazyDowncall("dcomp_plane_set_content_size", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhPlaneSetBounds by lazyDowncall(
        "dcomp_plane_set_bounds",
        FunctionDescriptor.of(
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
            ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
        )
    )
    private val mhPlaneSetVisible by lazyDowncall("dcomp_plane_set_visible", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhPlaneGetNativeVisual by lazyDowncall("dcomp_plane_get_native_visual", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS))

    private val mhSetTitle by lazyDowncall("dcomp_window_set_title", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhSetAppId by lazyDowncall("dcomp_window_set_app_id", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhSetCursor by lazyDowncall("dcomp_window_set_cursor", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhSetPlacementMode by lazyDowncall("dcomp_window_set_placement_mode", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhSetAlwaysOnTop by lazyDowncall("dcomp_window_set_always_on_top", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhSetMinMaxSize by lazyDowncall("dcomp_window_set_min_max_size", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhSetDarkTitlebar by lazyDowncall("dcomp_window_set_dark_titlebar", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhSetIconBgra by lazyDowncall("dcomp_window_set_icon_bgra", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhGetPlacement by lazyDowncall("dcomp_window_get_placement", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhSetPlacement by lazyDowncall("dcomp_window_set_placement", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhSetBoundsPx by lazyDowncall("dcomp_window_set_bounds_px", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhGetClientRectScreen by lazyDowncall("dcomp_window_get_client_rect_screen", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhClipboardGetText by lazyDowncall("dcomp_clipboard_get_text", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhClipboardSetText by lazyDowncall("dcomp_clipboard_set_text", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhClipboardHasText by lazyDowncall("dcomp_clipboard_has_text", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhOpenUri by lazyDowncall("dcomp_open_uri", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhGetHwnd by lazyDowncall("dcomp_window_get_hwnd", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS))
    private val mhBringToFront by lazyDowncall("dcomp_window_bring_to_front", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhGetDecorationMode by lazyDowncall("dcomp_window_get_decoration_mode", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhIsConfigured by lazyDowncall("dcomp_window_is_configured", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhBeginMove by lazyDowncall("dcomp_window_begin_move", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
    private val mhBeginResize by lazyDowncall("dcomp_window_begin_resize", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhShowWindowMenu by lazyDowncall("dcomp_window_show_window_menu", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhSetActiveGesture by lazyDowncall("dcomp_window_set_active_gesture", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhGetSystemTheme by lazyDowncall("dcomp_get_system_theme", FunctionDescriptor.of(ValueLayout.JAVA_INT))
    private val mhGetShellTheme by lazyDowncall("dcomp_get_shell_theme", FunctionDescriptor.of(ValueLayout.JAVA_INT))
    private val mhGetDoubleClickTimeMs by lazyDowncall("dcomp_get_double_click_time_ms", FunctionDescriptor.of(ValueLayout.JAVA_INT))
    private val mhGetDoubleClickSizePx by lazyDowncall(
        "dcomp_window_get_double_click_size_px",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
    )

    private val mhSetImeCallback by lazyDowncall(
        "dcomp_window_set_ime_callback",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
    )
    private val mhSetImeState by lazyDowncall(
        "dcomp_window_set_ime_state",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
    )
    private val mhResetIme by lazyDowncall(
        "dcomp_window_reset_ime",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
    )

    fun getAbiVersion(): Int = mhGetAbiVersion.invokeExact() as Int
    fun globalInit(flags: Int): Int = mhGlobalInit.invokeExact(DcompAbi.ABI_VERSION, flags) as Int
    fun prewarmD3D12Async(): Int = mhPrewarmD3D12Async.invokeExact() as Int
    fun globalShutdown() { mhGlobalShutdown.invokeExact() }
    fun getDebugErrorCount(): Int = mhGetDebugErrorCount.invokeExact() as Int
    fun resetDebugErrorCount() { mhResetDebugErrorCount.invokeExact() }
    fun isDxgiDebugAvailable(): Boolean = (mhIsDxgiDebugAvailable.invokeExact() as Int) != 0

    fun reportLiveObjects(): Int = Arena.ofConfined().use { arena ->
        val out = arena.allocate(ValueLayout.JAVA_INT)
        val res = mhReportLiveObjects.invokeExact(out) as Int
        checkOk(res, "dcomp_report_live_objects")
        out.get(ValueLayout.JAVA_INT, 0)
    }

    fun createWindow(
        widthDp: Int,
        heightDp: Int,
        x: Int,
        y: Int,
        resizable: Boolean,
        decorated: Boolean,
        darkTitlebar: Boolean,
        alwaysOnTop: Boolean,
        title: String,
        initialPlacement: NativePlacement? = null,
    ): MemorySegment = Arena.ofConfined().use { arena ->
        val cfg = DcompStructs.allocateWindowConfig(
            arena = arena,
            widthDp = widthDp,
            heightDp = heightDp,
            x = x,
            y = y,
            resizable = resizable,
            decorated = decorated,
            darkTitlebar = darkTitlebar,
            alwaysOnTop = alwaysOnTop,
            title = DcompStructs.allocateUtf16(arena, title),
            initialPlacement = initialPlacement?.let { DcompStructs.allocatePlacement(arena, it) } ?: MemorySegment.NULL,
        )
        val outWin = arena.allocate(ValueLayout.ADDRESS)
        val res = mhWindowCreate.invokeExact(cfg, outWin) as Int
        checkOk(res, "dcomp_window_create")
        outWin.get(ValueLayout.ADDRESS, 0L)
    }

    fun destroyWindow(win: MemorySegment) { mhWindowDestroy.invokeExact(win) }
    fun showWindow(win: MemorySegment, visible: Boolean) { mhWindowShow.invokeExact(win, if (visible) 1 else 0) }
    fun wakeWindow(win: MemorySegment) { mhWindowWake.invokeExact(win) }

    /** [onEvent] returns whether the application consumed a key event; the result of other events is ignored. */
    fun setCallbacks(arena: Arena, win: MemorySegment, onEvent: (NativeEventData) -> Boolean) {
        val type = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        val stub = upcallStub(EventUpcallBridge(onEvent), type, arena)
        mhWindowSetCallbacks.invokeExact(win, stub, MemorySegment.NULL)
    }

    fun clearCallbacks(win: MemorySegment) {
        mhWindowSetCallbacks.invokeExact(win, MemorySegment.NULL, MemorySegment.NULL)
        mhSetImeCallback.invokeExact(win, MemorySegment.NULL, MemorySegment.NULL)
    }

    fun setImeCallback(arena: Arena, win: MemorySegment, onIme: (NativeImeUpdateData) -> Unit) {
        val type = FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        val stub = upcallStub(ImeUpcallBridge(onIme), type, arena)
        mhSetImeCallback.invokeExact(win, stub, MemorySegment.NULL)
    }

    private fun upcallStub(bridge: Any, type: FunctionDescriptor, arena: Arena): MemorySegment =
        linker.upcallStub(MethodHandles.lookup().bind(bridge, "invoke", type.toMethodType()), type, arena)

    fun setImeState(win: MemorySegment, state: NativeImeStateData) {
        Arena.ofConfined().use { arena ->
            mhSetImeState.invokeExact(win, DcompStructs.allocateImeState(arena, state))
            Unit
        }
    }

    fun resetIme(win: MemorySegment, sessionId: Long) {
        mhResetIme.invokeExact(win, sessionId)
    }

    fun pollEvents(win: MemorySegment, quitOut: MemorySegment): Boolean {
        val res = mhWindowPollEvents.invokeExact(win, quitOut) as Int
        if (res == DcompAbi.ERR_DISCONNECTED) throw WindowLostException("dcomp_window_poll_events")
        checkOk(res, "dcomp_window_poll_events")
        return quitOut.get(ValueLayout.JAVA_INT, 0L) != 0
    }

    /** Returns 1 when a frame slot is available, 0 after an event or timeout, or [WAIT_DEVICE_LOST]. */
    fun waitEvents(win: MemorySegment, timeoutMs: Int, waitForFrameLatency: Boolean, frameReadyOut: MemorySegment): Int {
        val res = mhWindowWaitEvents.invokeExact(win, timeoutMs, if (waitForFrameLatency) 1 else 0, frameReadyOut) as Int
        if (res == DcompAbi.ERR_DEVICE_LOST) return WAIT_DEVICE_LOST
        if (res == DcompAbi.ERR_DISCONNECTED) throw WindowLostException("dcomp_window_wait_events")
        checkOk(res, "dcomp_window_wait_events")
        return frameReadyOut.get(ValueLayout.JAVA_INT, 0L)
    }

    fun getBackendType(win: MemorySegment): Int = mhGetBackendType.invokeExact(win) as Int

    fun getD3D12Handles(win: MemorySegment): NativeD3D12Handles = Arena.ofConfined().use { arena ->
        val seg = DcompStructs.allocate(arena, DcompStructs.D3D12_HANDLES_SIZE)
        val res = mhGetD3D12Handles.invokeExact(win, seg) as Int
        checkOk(res, "dcomp_window_get_d3d12_handles")
        DcompStructs.readD3D12Handles(seg)
    }

    fun getGLHandles(win: MemorySegment): NativeGLHandles = Arena.ofConfined().use { arena ->
        val seg = DcompStructs.allocate(arena, DcompStructs.GL_HANDLES_SIZE)
        val res = mhGetGLHandles.invokeExact(win, seg) as Int
        checkOk(res, "dcomp_window_get_gl_handles")
        DcompStructs.readGLHandles(seg)
    }

    fun getBackbuffer(win: MemorySegment, index: Int): Long = Arena.ofConfined().use { arena ->
        val out = arena.allocate(ValueLayout.JAVA_LONG)
        val res = mhGetBackbuffer.invokeExact(win, index, out) as Int
        checkOk(res, "dcomp_window_get_backbuffer")
        out.get(ValueLayout.JAVA_LONG, 0L)
    }

    fun getSkiaDevice(win: MemorySegment): Long = mhGetSkiaDevice.invokeExact(win) as Long
    fun getCurrentBackbufferIndex(win: MemorySegment): Int = mhGetCurrentBackbufferIndex.invokeExact(win) as Int
    fun prepareBackbuffer(win: MemorySegment, index: Int): Int = mhPrepareBackbuffer.invokeExact(win, index) as Int
    fun resizeSwapchain(win: MemorySegment, widthPx: Int, heightPx: Int): Int = mhResizeSwapchain.invokeExact(win, widthPx, heightPx) as Int
    fun presentAndCommit(win: MemorySegment, syncInterval: Int): Int = mhPresentAndCommit.invokeExact(win, syncInterval) as Int
    fun commitVisuals(win: MemorySegment): Int = mhCommitVisuals.invokeExact(win) as Int
    fun recreateGraphics(win: MemorySegment, preferWarp: Boolean): Int {
        val res = mhRecreateGraphics.invokeExact(win, if (preferWarp) 1 else 0) as Int
        if (res == DcompAbi.ERR_DISCONNECTED) throw WindowLostException("dcomp_window_recreate_graphics")
        return res
    }
    fun isDebugLayerActive(win: MemorySegment): Boolean = (mhIsDebugLayerActive.invokeExact(win) as Int) != 0

    fun getAdapterName(win: MemorySegment): String = Arena.ofConfined().use { arena ->
        val outChars = arena.allocate(ValueLayout.JAVA_INT)
        val res1 = mhGetAdapterName.invokeExact(win, MemorySegment.NULL, 0, outChars) as Int
        if (res1 != DcompAbi.OK) return ""
        val chars = outChars.get(ValueLayout.JAVA_INT, 0L)
        if (chars <= 0) return ""
        val buf = arena.allocate((chars.toLong() + 1L) * 2L, 2L)
        val res2 = mhGetAdapterName.invokeExact(win, buf, chars + 1, outChars) as Int
        if (res2 != DcompAbi.OK) return ""
        val actual = outChars.get(ValueLayout.JAVA_INT, 0L).coerceIn(0, chars)
        DcompStructs.readUtf16(buf, actual)
    }

    fun createPlane(win: MemorySegment, layer: Int, zOrder: Int): MemorySegment = Arena.ofConfined().use { arena ->
        val out = arena.allocate(ValueLayout.ADDRESS)
        val res = mhPlaneCreate.invokeExact(win, layer, zOrder, out) as Int
        checkOk(res, "dcomp_plane_create")
        out.get(ValueLayout.ADDRESS, 0L)
    }

    fun destroyPlane(plane: MemorySegment) { mhPlaneDestroy.invokeExact(plane) }
    fun setPlaneSwapchain(plane: MemorySegment, swapChainPtr: Long): Int = mhPlaneSetSwapchain.invokeExact(plane, swapChainPtr) as Int
    fun setPlaneContentSize(plane: MemorySegment, widthPx: Int, heightPx: Int): Int = mhPlaneSetContentSize.invokeExact(plane, widthPx, heightPx) as Int
    fun setPlaneBounds(
        plane: MemorySegment,
        x: Float, y: Float, width: Float, height: Float,
        clipLeft: Float, clipTop: Float, clipRight: Float, clipBottom: Float,
    ): Int = mhPlaneSetBounds.invokeExact(plane, x, y, width, height, clipLeft, clipTop, clipRight, clipBottom) as Int
    fun setPlaneVisible(plane: MemorySegment, visible: Boolean): Int = mhPlaneSetVisible.invokeExact(plane, if (visible) 1 else 0) as Int
    fun getPlaneNativeVisual(plane: MemorySegment): Long = mhPlaneGetNativeVisual.invokeExact(plane) as Long

    fun setTitle(win: MemorySegment, title: String) {
        Arena.ofConfined().use { arena ->
            mhSetTitle.invokeExact(win, DcompStructs.allocateUtf16(arena, title))
            Unit
        }
    }

    fun setAppId(win: MemorySegment, appId: String) {
        Arena.ofConfined().use { arena ->
            mhSetAppId.invokeExact(win, DcompStructs.allocateUtf16(arena, appId))
            Unit
        }
    }

    fun setCursor(win: MemorySegment, cursorId: Int) { mhSetCursor.invokeExact(win, cursorId) }
    fun setPlacementMode(win: MemorySegment, mode: Int) { mhSetPlacementMode.invokeExact(win, mode) }
    fun setAlwaysOnTop(win: MemorySegment, enabled: Boolean) { mhSetAlwaysOnTop.invokeExact(win, if (enabled) 1 else 0) }
    fun setMinMaxSize(win: MemorySegment, minW: Int, minH: Int, maxW: Int, maxH: Int) { mhSetMinMaxSize.invokeExact(win, minW, minH, maxW, maxH) }
    fun setDarkTitlebar(win: MemorySegment, enabled: Boolean) { mhSetDarkTitlebar.invokeExact(win, if (enabled) 1 else 0) }

    /** [size] is one of [DcompAbi]'s `ICON_SIZE_*`. */
    fun setIconBgra(win: MemorySegment, size: Int, bgra: ByteArray, width: Int, height: Int): Int = Arena.ofConfined().use { arena ->
        val byteCount = width * height * 4
        val seg = arena.allocate(byteCount.toLong())
        MemorySegment.copy(bgra, 0, seg, ValueLayout.JAVA_BYTE, 0L, byteCount)
        mhSetIconBgra.invokeExact(win, size, seg, width, height) as Int
    }

    fun getPlacement(win: MemorySegment): NativePlacement = Arena.ofConfined().use { arena ->
        val seg = DcompStructs.allocate(arena, DcompStructs.WINDOW_PLACEMENT_SIZE)
        val res = mhGetPlacement.invokeExact(win, seg) as Int
        checkOk(res, "dcomp_window_get_placement")
        DcompStructs.readPlacement(seg)
    }

    fun setPlacement(win: MemorySegment, placement: NativePlacement): Int = Arena.ofConfined().use { arena ->
        mhSetPlacement.invokeExact(win, DcompStructs.allocatePlacement(arena, placement)) as Int
    }

    fun setBoundsPx(win: MemorySegment, x: Int, y: Int, widthPx: Int, heightPx: Int): Int =
        mhSetBoundsPx.invokeExact(win, x, y, widthPx, heightPx) as Int

    fun getClientRectScreen(win: MemorySegment): IntArray = Arena.ofConfined().use { arena ->
        val l = arena.allocate(ValueLayout.JAVA_INT)
        val t = arena.allocate(ValueLayout.JAVA_INT)
        val r = arena.allocate(ValueLayout.JAVA_INT)
        val b = arena.allocate(ValueLayout.JAVA_INT)
        val res = mhGetClientRectScreen.invokeExact(win, l, t, r, b) as Int
        checkOk(res, "dcomp_window_get_client_rect_screen")
        intArrayOf(
            l.get(ValueLayout.JAVA_INT, 0L),
            t.get(ValueLayout.JAVA_INT, 0L),
            r.get(ValueLayout.JAVA_INT, 0L),
            b.get(ValueLayout.JAVA_INT, 0L),
        )
    }

    fun clipboardGetText(win: MemorySegment): String? {
        var capacity = 4096
        // The clipboard can grow between two calls on Windows, so a reported size may be stale by the retry.
        repeat(3) {
            Arena.ofConfined().use { arena ->
                val outChars = arena.allocate(ValueLayout.JAVA_INT)
                val buf = arena.allocate(capacity * 2L, 2L)
                val res = mhClipboardGetText.invokeExact(win, buf, capacity, outChars) as Int
                val chars = outChars.get(ValueLayout.JAVA_INT, 0L)
                when (res) {
                    DcompAbi.OK -> return DcompStructs.readUtf16(buf, chars)
                    DcompAbi.ERR_BUFFER_TOO_SMALL -> capacity = chars + 1
                    else -> return null
                }
            }
        }
        return null
    }

    fun clipboardSetText(win: MemorySegment, text: String): Int = Arena.ofConfined().use { arena ->
        mhClipboardSetText.invokeExact(win, DcompStructs.allocateUtf16(arena, text), text.length) as Int
    }

    fun clipboardHasText(win: MemorySegment): Boolean = (mhClipboardHasText.invokeExact(win) as Int) != 0

    fun openUri(uri: String): Int = Arena.ofConfined().use { arena ->
        mhOpenUri.invokeExact(DcompStructs.allocateUtf16(arena, uri)) as Int
    }

    fun getHwnd(win: MemorySegment): Long = mhGetHwnd.invokeExact(win) as Long
    fun bringToFront(win: MemorySegment, activationToken: String? = null): Boolean = Arena.ofConfined().use { arena ->
        val tokenSeg = if (!activationToken.isNullOrEmpty()) DcompStructs.allocateUtf16(arena, activationToken) else MemorySegment.NULL
        (mhBringToFront.invokeExact(win, tokenSeg) as Int) != 0
    }
    fun getDecorationMode(win: MemorySegment): Int = mhGetDecorationMode.invokeExact(win) as Int
    fun isConfigured(win: MemorySegment): Boolean = (mhIsConfigured.invokeExact(win) as Int) != 0
    fun beginMove(win: MemorySegment) { mhBeginMove.invokeExact(win) }
    fun beginResize(win: MemorySegment, edge: Int) { mhBeginResize.invokeExact(win, edge) }
    fun showWindowMenu(win: MemorySegment, xPx: Int, yPx: Int) { mhShowWindowMenu.invokeExact(win, xPx, yPx) }
    fun setActiveGesture(win: MemorySegment, isTouch: Boolean, id: Int) { mhSetActiveGesture.invokeExact(win, if (isTouch) 1 else 0, id) }
    fun getSystemTheme(): Int = mhGetSystemTheme.invokeExact() as Int
    fun getShellTheme(): Int = mhGetShellTheme.invokeExact() as Int
    fun getDoubleClickTimeMs(): Long = (mhGetDoubleClickTimeMs.invokeExact() as Int).toLong().coerceIn(100L, 2000L)
    fun getDoubleClickSizePx(win: MemorySegment): Pair<Int, Int> = Arena.ofConfined().use { arena ->
        val outW = arena.allocate(ValueLayout.JAVA_INT)
        val outH = arena.allocate(ValueLayout.JAVA_INT)
        mhGetDoubleClickSizePx.invokeExact(win, outW, outH)
        val w = outW.get(ValueLayout.JAVA_INT, 0L).coerceIn(1, 256)
        val h = outH.get(ValueLayout.JAVA_INT, 0L).coerceIn(1, 256)
        w to h
    }

    // An exception that escapes an upcall terminates the JVM, so both bridges end in a catch-all.
    private class EventUpcallBridge(private val callback: (NativeEventData) -> Boolean) {
        @Suppress("unused")
        fun invoke(userData: MemorySegment, event: MemorySegment): Int =
            try {
                if (callback(DcompStructs.readEvent(event.reinterpret(DcompStructs.EVENT_SIZE)))) 1 else 0
            } catch (t: Throwable) {
                System.err.println("[compose-dcomp] Uncaught exception at native event upcall boundary: ${t.stackTraceToString()}")
                0
            }
    }

    private class ImeUpcallBridge(private val callback: (NativeImeUpdateData) -> Unit) {
        @Suppress("unused")
        fun invoke(userData: MemorySegment, update: MemorySegment) {
            try {
                callback(DcompStructs.readImeUpdate(update.reinterpret(DcompStructs.IME_UPDATE_SIZE)))
            } catch (t: Throwable) {
                System.err.println("[compose-dcomp] Uncaught exception at native IME upcall boundary: ${t.stackTraceToString()}")
            }
        }
    }

    companion object {
        /** [waitEvents] result: the GPU device was removed and graphics must be recreated. */
        const val WAIT_DEVICE_LOST: Int = -1

        @Volatile
        private var instance: DcompNative? = null

        fun load(explicitPath: Path? = null): DcompNative {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
                val isWin = os.contains("win")
                val isLinux = os.contains("linux")
                check(isWin || isLinux) {
                    "compose-dcomp requires Windows (DirectComposition) or Linux (Wayland), found os.name='$os'"
                }
                val libPath = resolveLibraryPath(explicitPath, isWin)
                val lookup = SymbolLookup.libraryLookup(libPath, Arena.global())
                val native = DcompNative(lookup)
                val ver = native.getAbiVersion()
                check(ver == DcompAbi.ABI_VERSION) {
                    "${libPath.fileName} ABI mismatch: expected ${DcompAbi.ABI_VERSION}, got $ver"
                }
                instance = native
                return native
            }
        }

        /** The `<os>-<arch>` directory under `/natives` that holds this platform's library. */
        fun archTag(isWin: Boolean): String {
            val arch = when (val osArch = System.getProperty("os.arch").lowercase(Locale.ROOT)) {
                "amd64", "x86_64" -> "x64"
                "aarch64" -> "arm64"
                else -> osArch
            }
            return "${if (isWin) "windows" else "linux"}-$arch"
        }

        private fun resolveLibraryPath(explicitPath: Path?, isWin: Boolean): Path {
            if (explicitPath != null) {
                require(Files.isRegularFile(explicitPath)) {
                    "Explicit nativeLibraryPath does not exist: ${explicitPath.toAbsolutePath()}"
                }
                return explicitPath.toAbsolutePath()
            }
            System.getProperty("compose.dcomp.native.path")?.takeIf { it.isNotBlank() }?.let { prop ->
                val p = Path.of(prop)
                require(Files.isRegularFile(p)) {
                    "-Dcompose.dcomp.native.path does not exist: ${p.toAbsolutePath()}"
                }
                return p.toAbsolutePath()
            }

            val libName = if (isWin) "dcomp_host.dll" else "libdcomp_host.so"
            val archTag = archTag(isWin)
            val resourcePath = "/natives/$archTag/$libName"
            val bytes = DcompNative::class.java.getResourceAsStream(resourcePath)?.use { it.readAllBytes() }
                ?: error(
                    "This compose-dcomp-host jar has no $resourcePath. " +
                        "Set -Dcompose.dcomp.native.path=<path> to load a local build."
                )
            val cacheRoot = if (isWin) {
                Path.of(System.getenv("LOCALAPPDATA") ?: System.getProperty("java.io.tmpdir"))
            } else {
                System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }?.let(Path::of)
                    ?: Path.of(System.getProperty("user.home"), ".cache")
            }
            return NativeLibraryCache.extract(
                cacheDir = cacheRoot.resolve("compose-dcomp").resolve("natives"),
                archTag = archTag,
                libName = libName,
                bytes = bytes,
            ).toAbsolutePath()
        }

        private fun checkOk(code: Int, call: String) {
            if (code != DcompAbi.OK) {
                error("$call failed: ${DcompAbi.resultName(code)} ($code)")
            }
        }
    }
}

/** The window's display connection is gone (Wayland: the compositor closed it, or ended it over an error). */
internal class WindowLostException(call: String) : IllegalStateException("$call: the display connection is gone")
