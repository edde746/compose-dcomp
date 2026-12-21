package dev.composedcomp.internal

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.StructLayout
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Locale

internal object DcompAbi {
    const val ABI_VERSION: Int = 5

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

    const val EVENT_NONE: Int = 0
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
    const val EVENT_ENTER_SIZE_MOVE: Int = 21
    const val EVENT_EXIT_SIZE_MOVE: Int = 22
    const val EVENT_SESSION_ENDING: Int = 23

    const val DECORATION_NONE: Int = 0
    const val DECORATION_SERVER_SIDE: Int = 1
    const val DECORATION_CLIENT_SIDE: Int = 2

    const val SYSTEM_THEME_UNKNOWN: Int = 0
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

    const val RESIZE_EDGE_NONE: Int = 0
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

    val EVENT_LAYOUT: StructLayout = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("type"),
        ValueLayout.JAVA_INT.withName("modifiers"),
        ValueLayout.JAVA_INT.withName("buttons_mask"),
        ValueLayout.JAVA_INT.withName("i0"),
        ValueLayout.JAVA_INT.withName("i1"),
        ValueLayout.JAVA_INT.withName("i2"),
        ValueLayout.JAVA_INT.withName("i3"),
        ValueLayout.JAVA_INT.withName("flags"),
        ValueLayout.JAVA_FLOAT.withName("f0"),
        ValueLayout.JAVA_FLOAT.withName("f1"),
        ValueLayout.JAVA_FLOAT.withName("f2"),
        ValueLayout.JAVA_FLOAT.withName("f3"),
        ValueLayout.JAVA_LONG.withName("timestamp_ms"),
        ValueLayout.JAVA_LONG.withName("reserved"),
    )

    val WINDOW_CONFIG_LAYOUT: StructLayout = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("struct_size"),
        ValueLayout.JAVA_INT.withName("width_dp"),
        ValueLayout.JAVA_INT.withName("height_dp"),
        ValueLayout.JAVA_INT.withName("x"),
        ValueLayout.JAVA_INT.withName("y"),
        ValueLayout.JAVA_INT.withName("resizable"),
        ValueLayout.JAVA_INT.withName("decorated"),
        ValueLayout.JAVA_INT.withName("visible"),
        ValueLayout.JAVA_INT.withName("dark_titlebar"),
        ValueLayout.JAVA_INT.withName("always_on_top"),
        ValueLayout.JAVA_INT.withName("prefer_warp"),
        ValueLayout.JAVA_INT.withName("debug_layer"),
        ValueLayout.ADDRESS.withName("title_utf16"),
        ValueLayout.ADDRESS.withName("initial_placement"),
    )

    val D3D12_HANDLES_LAYOUT: StructLayout = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("struct_size"),
        ValueLayout.JAVA_INT.withName("buffer_count"),
        ValueLayout.JAVA_INT.withName("dxgi_format"),
        ValueLayout.JAVA_INT.withName("is_warp"),
        ValueLayout.JAVA_INT.withName("width_px"),
        ValueLayout.JAVA_INT.withName("height_px"),
        ValueLayout.JAVA_FLOAT.withName("dpi_scale"),
        ValueLayout.JAVA_INT.withName("reserved"),
        ValueLayout.JAVA_LONG.withName("adapter_ptr"),
        ValueLayout.JAVA_LONG.withName("device_ptr"),
        ValueLayout.JAVA_LONG.withName("command_queue_ptr"),
    )

    val GL_HANDLES_LAYOUT: StructLayout = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("struct_size"),
        ValueLayout.JAVA_INT.withName("width_px"),
        ValueLayout.JAVA_INT.withName("height_px"),
        ValueLayout.JAVA_FLOAT.withName("dpi_scale"),
        ValueLayout.JAVA_INT.withName("is_software"),
        ValueLayout.JAVA_INT.withName("fbo_id"),
        ValueLayout.JAVA_INT.withName("gl_format"),
        ValueLayout.JAVA_INT.withName("stencil_bits"),
        ValueLayout.JAVA_INT.withName("sample_count"),
        ValueLayout.JAVA_INT.withName("reserved"),
        ValueLayout.JAVA_LONG.withName("wl_display_ptr"),
        ValueLayout.JAVA_LONG.withName("wl_surface_ptr"),
        ValueLayout.JAVA_LONG.withName("egl_display_ptr"),
        ValueLayout.JAVA_LONG.withName("egl_context_ptr"),
        ValueLayout.JAVA_LONG.withName("get_proc_ctx_ptr"),
        ValueLayout.JAVA_LONG.withName("get_proc_fn_ptr"),
    )

    val WINDOW_PLACEMENT_LAYOUT: StructLayout = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("struct_size"),
        ValueLayout.JAVA_INT.withName("x"),
        ValueLayout.JAVA_INT.withName("y"),
        ValueLayout.JAVA_INT.withName("width"),
        ValueLayout.JAVA_INT.withName("height"),
        ValueLayout.JAVA_INT.withName("mode"),
    )

    val IME_UPDATE_LAYOUT: StructLayout = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("struct_size"),
        ValueLayout.JAVA_INT.withName("flags"),
        ValueLayout.JAVA_LONG.withName("session_id"),
        ValueLayout.ADDRESS.withName("commit_utf16"),
        ValueLayout.JAVA_INT.withName("commit_len"),
        ValueLayout.JAVA_INT.withName("delete_before_u16"),
        ValueLayout.ADDRESS.withName("preedit_utf16"),
        ValueLayout.JAVA_INT.withName("preedit_len"),
        ValueLayout.JAVA_INT.withName("delete_after_u16"),
        ValueLayout.JAVA_INT.withName("preedit_cursor_start"),
        ValueLayout.JAVA_INT.withName("preedit_cursor_end"),
        ValueLayout.JAVA_LONG.withName("reserved"),
    )

    val IME_STATE_LAYOUT: StructLayout = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("struct_size"),
        ValueLayout.JAVA_INT.withName("flags"),
        ValueLayout.JAVA_LONG.withName("session_id"),
        ValueLayout.JAVA_INT.withName("purpose"),
        ValueLayout.JAVA_INT.withName("cursor_x_px"),
        ValueLayout.JAVA_INT.withName("cursor_y_px"),
        ValueLayout.JAVA_INT.withName("cursor_w_px"),
        ValueLayout.JAVA_INT.withName("cursor_h_px"),
        ValueLayout.JAVA_INT.withName("surrounding_cursor"),
        ValueLayout.JAVA_INT.withName("surrounding_anchor"),
        ValueLayout.JAVA_INT.withName("surrounding_len"),
        ValueLayout.ADDRESS.withName("surrounding_utf16"),
    )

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
    val modifiers: Int,
    val buttonsMask: Int,
    val i0: Int,
    val i1: Int,
    val i2: Int,
    val i3: Int,
    val flags: Int,
    val f0: Float,
    val f1: Float,
    val f2: Float,
    val f3: Float,
    val timestampMs: Long,
    val reserved: Long,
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
    val eglDisplayPtr: Long,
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

internal class DcompNative private constructor(private val lookup: SymbolLookup) {
    private val linker: Linker = Linker.nativeLinker()

    private fun lazyDowncall(name: String, desc: FunctionDescriptor): Lazy<MethodHandle> =
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            val sym = lookup.find(name).orElseThrow {
                UnsatisfiedLinkError("Symbol '$name' not found in native host library")
            }
            linker.downcallHandle(sym, desc)
        }

    // All downcalls bind lazily on first use so startup does not generate ~50 unused hidden FFM stub classes
    // before dcomp_prewarm_d3d12_async() can launch the GPU driver thread.
    private val mhGetAbiVersion by lazyDowncall("dcomp_get_abi_version", FunctionDescriptor.of(ValueLayout.JAVA_INT))
    private val mhGlobalInit by lazyDowncall("dcomp_global_init", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhPrewarmD3D12Async by lazyDowncall("dcomp_prewarm_d3d12_async", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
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
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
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
    private val mhWaitForBackbuffer by lazyDowncall("dcomp_window_wait_for_backbuffer", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhPrepareBackbuffer by lazyDowncall("dcomp_window_prepare_backbuffer", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhDrainGpu by lazyDowncall("dcomp_window_drain_gpu", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhResizeSwapchain by lazyDowncall("dcomp_window_resize_swapchain", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhPresentAndCommit by lazyDowncall("dcomp_window_present_and_commit", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhCommitVisuals by lazyDowncall("dcomp_window_commit_visuals", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhRecreateGraphics by lazyDowncall("dcomp_window_recreate_graphics", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhGetAdapterName by lazyDowncall("dcomp_window_get_adapter_name", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhPollDebugErrors by lazyDowncall("dcomp_window_poll_debug_errors", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhGetPresentCount by lazyDowncall("dcomp_window_get_present_count", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS))
    private val mhIsDebugLayerActive by lazyDowncall("dcomp_window_is_debug_layer_active", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))

    private val mhPlaneCreate by lazyDowncall("dcomp_plane_create", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhPlaneDestroy by lazyDowncall("dcomp_plane_destroy", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
    private val mhPlaneSetSwapchain by lazyDowncall("dcomp_plane_set_content_swapchain", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG))
    private val mhPlaneSetVisual by lazyDowncall("dcomp_plane_set_content_visual", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG))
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
    private val mhSetIconBgraSized by lazyDowncall("dcomp_window_set_icon_bgra_sized", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhGetPlacement by lazyDowncall("dcomp_window_get_placement", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhSetPlacement by lazyDowncall("dcomp_window_set_placement", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhSetBoundsPx by lazyDowncall("dcomp_window_set_bounds_px", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhGetClientRectScreen by lazyDowncall("dcomp_window_get_client_rect_screen", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhClipboardGetText by lazyDowncall("dcomp_clipboard_get_text", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhClipboardSetText by lazyDowncall("dcomp_clipboard_set_text", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhOpenUri by lazyDowncall("dcomp_open_uri", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhGetHwnd by lazyDowncall("dcomp_window_get_hwnd", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS))
    private val mhGetWheelScrollLines by lazyDowncall("dcomp_get_wheel_scroll_lines", FunctionDescriptor.of(ValueLayout.JAVA_INT))
    private val mhBringToFront by lazyDowncall("dcomp_window_bring_to_front", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    private val mhGetDecorationMode by lazyDowncall("dcomp_window_get_decoration_mode", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhIsConfigured by lazyDowncall("dcomp_window_is_configured", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhSetActiveGesture by lazyDowncall("dcomp_window_set_active_gesture", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhBeginMove by lazyDowncall("dcomp_window_begin_move", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
    private val mhBeginResize by lazyDowncall("dcomp_window_begin_resize", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    private val mhShowWindowMenu by lazyDowncall("dcomp_window_show_window_menu", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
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

    private val mhSynthCreate by lazyDowncall("dcomp_synth_underlay_create", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    private val mhSynthDestroy by lazyDowncall("dcomp_synth_underlay_destroy", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
    private val mhSynthGetSwapchain by lazyDowncall("dcomp_synth_underlay_get_swapchain", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS))
    private val mhSynthResize by lazyDowncall("dcomp_synth_underlay_resize", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
    private val mhSynthRenderFrame by lazyDowncall("dcomp_synth_underlay_render_frame", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_FLOAT))
    private val mhSynthGetPresentCount by lazyDowncall("dcomp_synth_underlay_get_present_count", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS))

    fun getAbiVersion(): Int = mhGetAbiVersion.invokeExact() as Int
    fun globalInit(flags: Int): Int = mhGlobalInit.invokeExact(DcompAbi.ABI_VERSION, flags) as Int
    fun prewarmD3D12Async(flags: Int): Int = mhPrewarmD3D12Async.invokeExact(flags) as Int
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
        visible: Boolean,
        darkTitlebar: Boolean,
        alwaysOnTop: Boolean,
        preferWarp: Boolean,
        debugLayer: Boolean,
        title: String,
        initialPlacement: NativePlacement? = null,
    ): MemorySegment = Arena.ofConfined().use { arena ->
        val cfg = arena.allocate(DcompAbi.WINDOW_CONFIG_LAYOUT)
        val titleSeg = allocateUtf16(arena, title)
        val placementSeg = if (initialPlacement != null) {
            val seg = arena.allocate(DcompAbi.WINDOW_PLACEMENT_LAYOUT)
            seg.set(ValueLayout.JAVA_INT, 0L, DcompAbi.WINDOW_PLACEMENT_LAYOUT.byteSize().toInt())
            seg.set(ValueLayout.JAVA_INT, 4L, initialPlacement.x)
            seg.set(ValueLayout.JAVA_INT, 8L, initialPlacement.y)
            seg.set(ValueLayout.JAVA_INT, 12L, initialPlacement.width)
            seg.set(ValueLayout.JAVA_INT, 16L, initialPlacement.height)
            seg.set(ValueLayout.JAVA_INT, 20L, initialPlacement.mode)
            seg
        } else {
            MemorySegment.NULL
        }
        cfg.set(ValueLayout.JAVA_INT, 0L, DcompAbi.WINDOW_CONFIG_LAYOUT.byteSize().toInt())
        cfg.set(ValueLayout.JAVA_INT, 4L, widthDp)
        cfg.set(ValueLayout.JAVA_INT, 8L, heightDp)
        cfg.set(ValueLayout.JAVA_INT, 12L, x)
        cfg.set(ValueLayout.JAVA_INT, 16L, y)
        cfg.set(ValueLayout.JAVA_INT, 20L, if (resizable) 1 else 0)
        cfg.set(ValueLayout.JAVA_INT, 24L, if (decorated) 1 else 0)
        cfg.set(ValueLayout.JAVA_INT, 28L, if (visible) 1 else 0)
        cfg.set(ValueLayout.JAVA_INT, 32L, if (darkTitlebar) 1 else 0)
        cfg.set(ValueLayout.JAVA_INT, 36L, if (alwaysOnTop) 1 else 0)
        cfg.set(ValueLayout.JAVA_INT, 40L, if (preferWarp) 1 else 0)
        cfg.set(ValueLayout.JAVA_INT, 44L, if (debugLayer) 1 else 0)
        cfg.set(ValueLayout.ADDRESS, 48L, titleSeg)
        cfg.set(ValueLayout.ADDRESS, 56L, placementSeg)

        val outWin = arena.allocate(ValueLayout.ADDRESS)
        val res = mhWindowCreate.invokeExact(cfg, outWin) as Int
        checkOk(res, "dcomp_window_create")
        outWin.get(ValueLayout.ADDRESS, 0L)
    }

    fun destroyWindow(win: MemorySegment) { mhWindowDestroy.invokeExact(win) }
    fun showWindow(win: MemorySegment, visible: Boolean) { mhWindowShow.invokeExact(win, if (visible) 1 else 0) }
    fun wakeWindow(win: MemorySegment) { mhWindowWake.invokeExact(win) }

    fun setCallbacks(
        arena: Arena,
        win: MemorySegment,
        onEvent: (NativeEventData) -> Unit,
        onSyncResize: (Int, Int, Float) -> Unit,
    ) {
        val eventBridge = EventUpcallBridge(onEvent)
        val resizeBridge = SyncResizeUpcallBridge(onSyncResize)

        val eventHandle = MethodHandles.lookup().bind(
            eventBridge,
            "invoke",
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java),
        )
        val eventStub = linker.upcallStub(
            eventHandle,
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
            arena,
        )

        val resizeHandle = MethodHandles.lookup().bind(
            resizeBridge,
            "invoke",
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Float::class.javaPrimitiveType),
        )
        val resizeStub = linker.upcallStub(
            resizeHandle,
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT),
            arena,
        )

        mhWindowSetCallbacks.invokeExact(win, eventStub, resizeStub, MemorySegment.NULL)
    }

    fun clearCallbacks(win: MemorySegment) {
        mhWindowSetCallbacks.invokeExact(win, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL)
        mhSetImeCallback.invokeExact(win, MemorySegment.NULL, MemorySegment.NULL)
    }

    fun setImeCallback(
        arena: Arena,
        win: MemorySegment,
        onIme: (NativeImeUpdateData) -> Unit,
    ) {
        val bridge = ImeUpcallBridge(onIme)
        val handle = MethodHandles.lookup().bind(
            bridge,
            "invoke",
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java),
        )
        val stub = linker.upcallStub(
            handle,
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
            arena,
        )
        mhSetImeCallback.invokeExact(win, stub, MemorySegment.NULL)
    }

    fun setImeState(win: MemorySegment, state: NativeImeStateData) {
        Arena.ofConfined().use { arena ->
            val seg = arena.allocate(DcompAbi.IME_STATE_LAYOUT)
            val isSecure = state.purpose == DcompAbi.IME_PURPOSE_PASSWORD
            val exportSurrounding = state.hasSurrounding && !isSecure
            var flags = 0
            if (state.enabled) flags = flags or DcompAbi.IME_STATE_ENABLED
            if (state.hasCursorRect) flags = flags or DcompAbi.IME_STATE_HAS_CURSOR_RECT
            if (exportSurrounding) flags = flags or DcompAbi.IME_STATE_HAS_SURROUNDING
            if (state.fromIme) flags = flags or DcompAbi.IME_STATE_FROM_IME

            val textSeg = if (exportSurrounding && state.surroundingText.isNotEmpty()) {
                allocateUtf16(arena, state.surroundingText)
            } else {
                MemorySegment.NULL
            }
            val textLen = if (exportSurrounding) state.surroundingText.length else 0

            seg.set(ValueLayout.JAVA_INT, 0L, DcompAbi.IME_STATE_LAYOUT.byteSize().toInt())
            seg.set(ValueLayout.JAVA_INT, 4L, flags)
            seg.set(ValueLayout.JAVA_LONG, 8L, state.sessionId)
            seg.set(ValueLayout.JAVA_INT, 16L, state.purpose)
            seg.set(ValueLayout.JAVA_INT, 20L, state.cursorXPx)
            seg.set(ValueLayout.JAVA_INT, 24L, state.cursorYPx)
            seg.set(ValueLayout.JAVA_INT, 28L, state.cursorWPx)
            seg.set(ValueLayout.JAVA_INT, 32L, state.cursorHPx)
            seg.set(ValueLayout.JAVA_INT, 36L, if (exportSurrounding) state.surroundingCursor else 0)
            seg.set(ValueLayout.JAVA_INT, 40L, if (exportSurrounding) state.surroundingAnchor else 0)
            seg.set(ValueLayout.JAVA_INT, 44L, textLen)
            seg.set(ValueLayout.ADDRESS, 48L, textSeg)
            mhSetImeState.invokeExact(win, seg)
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

    fun waitEvents(win: MemorySegment, timeoutMs: Int, waitForFrameLatency: Boolean, frameReadyOut: MemorySegment): Int {
        val res = mhWindowWaitEvents.invokeExact(win, timeoutMs, if (waitForFrameLatency) 1 else 0, frameReadyOut) as Int
        if (res == DcompAbi.ERR_DISCONNECTED) throw WindowLostException("dcomp_window_wait_events")
        checkOk(res, "dcomp_window_wait_events")
        return frameReadyOut.get(ValueLayout.JAVA_INT, 0L)
    }

    fun getBackendType(win: MemorySegment): Int = mhGetBackendType.invokeExact(win) as Int

    fun getD3D12Handles(win: MemorySegment): NativeD3D12Handles = Arena.ofConfined().use { arena ->
        val seg = arena.allocate(DcompAbi.D3D12_HANDLES_LAYOUT)
        seg.set(ValueLayout.JAVA_INT, 0L, DcompAbi.D3D12_HANDLES_LAYOUT.byteSize().toInt())
        val res = mhGetD3D12Handles.invokeExact(win, seg) as Int
        checkOk(res, "dcomp_window_get_d3d12_handles")
        NativeD3D12Handles(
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
    }

    fun getGLHandles(win: MemorySegment): NativeGLHandles = Arena.ofConfined().use { arena ->
        val seg = arena.allocate(DcompAbi.GL_HANDLES_LAYOUT)
        seg.set(ValueLayout.JAVA_INT, 0L, DcompAbi.GL_HANDLES_LAYOUT.byteSize().toInt())
        val res = mhGetGLHandles.invokeExact(win, seg) as Int
        checkOk(res, "dcomp_window_get_gl_handles")
        NativeGLHandles(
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
            eglDisplayPtr = seg.get(ValueLayout.JAVA_LONG, 56L),
            eglContextPtr = seg.get(ValueLayout.JAVA_LONG, 64L),
            getProcCtxPtr = seg.get(ValueLayout.JAVA_LONG, 72L),
            getProcFnPtr = seg.get(ValueLayout.JAVA_LONG, 80L),
        )
    }

    fun getBackbuffer(win: MemorySegment, index: Int): Long = Arena.ofConfined().use { arena ->
        val out = arena.allocate(ValueLayout.JAVA_LONG)
        val res = mhGetBackbuffer.invokeExact(win, index, out) as Int
        checkOk(res, "dcomp_window_get_backbuffer")
        out.get(ValueLayout.JAVA_LONG, 0L)
    }

    fun getSkiaDevice(win: MemorySegment): Long = mhGetSkiaDevice.invokeExact(win) as Long
    fun getCurrentBackbufferIndex(win: MemorySegment): Int = mhGetCurrentBackbufferIndex.invokeExact(win) as Int
    fun waitForBackbuffer(win: MemorySegment, index: Int): Int = mhWaitForBackbuffer.invokeExact(win, index) as Int
    fun prepareBackbuffer(win: MemorySegment, index: Int): Int = mhPrepareBackbuffer.invokeExact(win, index) as Int
    fun drainGpu(win: MemorySegment): Int = mhDrainGpu.invokeExact(win) as Int
    fun resizeSwapchain(win: MemorySegment, widthPx: Int, heightPx: Int): Int = mhResizeSwapchain.invokeExact(win, widthPx, heightPx) as Int
    fun presentAndCommit(win: MemorySegment, syncInterval: Int, flags: Int): Int = mhPresentAndCommit.invokeExact(win, syncInterval, flags) as Int
    fun commitVisuals(win: MemorySegment): Int = mhCommitVisuals.invokeExact(win) as Int
    fun recreateGraphics(win: MemorySegment, preferWarp: Boolean): Int = mhRecreateGraphics.invokeExact(win, if (preferWarp) 1 else 0) as Int
    fun pollDebugErrors(win: MemorySegment): Int = mhPollDebugErrors.invokeExact(win) as Int
    fun getPresentCount(win: MemorySegment): Long = mhGetPresentCount.invokeExact(win) as Long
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
        readUtf16(buf, actual)
    }

    fun createPlane(win: MemorySegment, layer: Int, zOrder: Int): MemorySegment = Arena.ofConfined().use { arena ->
        val out = arena.allocate(ValueLayout.ADDRESS)
        val res = mhPlaneCreate.invokeExact(win, layer, zOrder, out) as Int
        checkOk(res, "dcomp_plane_create")
        out.get(ValueLayout.ADDRESS, 0L)
    }

    fun destroyPlane(plane: MemorySegment) { mhPlaneDestroy.invokeExact(plane) }
    fun setPlaneSwapchain(plane: MemorySegment, swapChainPtr: Long): Int = mhPlaneSetSwapchain.invokeExact(plane, swapChainPtr) as Int
    fun setPlaneVisual(plane: MemorySegment, visualPtr: Long): Int = mhPlaneSetVisual.invokeExact(plane, visualPtr) as Int
    fun setPlaneBounds(
        plane: MemorySegment,
        x: Float, y: Float, width: Float, height: Float,
        clipLeft: Float, clipTop: Float, clipRight: Float, clipBottom: Float,
    ): Int = mhPlaneSetBounds.invokeExact(plane, x, y, width, height, clipLeft, clipTop, clipRight, clipBottom) as Int
    fun setPlaneVisible(plane: MemorySegment, visible: Boolean): Int = mhPlaneSetVisible.invokeExact(plane, if (visible) 1 else 0) as Int
    fun getPlaneNativeVisual(plane: MemorySegment): Long = mhPlaneGetNativeVisual.invokeExact(plane) as Long

    fun setTitle(win: MemorySegment, title: String) {
        Arena.ofConfined().use { arena ->
            mhSetTitle.invokeExact(win, allocateUtf16(arena, title))
            Unit
        }
    }

    fun setAppId(win: MemorySegment, appId: String) {
        Arena.ofConfined().use { arena ->
            mhSetAppId.invokeExact(win, allocateUtf16(arena, appId))
            Unit
        }
    }

    fun setCursor(win: MemorySegment, cursorId: Int) { mhSetCursor.invokeExact(win, cursorId) }
    fun setPlacementMode(win: MemorySegment, mode: Int) { mhSetPlacementMode.invokeExact(win, mode) }
    fun setAlwaysOnTop(win: MemorySegment, enabled: Boolean) { mhSetAlwaysOnTop.invokeExact(win, if (enabled) 1 else 0) }
    fun setMinMaxSize(win: MemorySegment, minW: Int, minH: Int, maxW: Int, maxH: Int) { mhSetMinMaxSize.invokeExact(win, minW, minH, maxW, maxH) }
    fun setDarkTitlebar(win: MemorySegment, enabled: Boolean) { mhSetDarkTitlebar.invokeExact(win, if (enabled) 1 else 0) }

    /** [size] is one of [DcompAbi]'s `ICON_SIZE_*`. */
    fun setIconBgra(win: MemorySegment, size: Int, bgra: ByteArray, width: Int, height: Int): Int {
        if (width !in 1..4096 || height !in 1..4096) return DcompAbi.ERR_INVALID_ARG
        val requiredBytes = width.toLong() * height.toLong() * 4L
        if (bgra.size.toLong() < requiredBytes) return DcompAbi.ERR_INVALID_ARG
        return Arena.ofConfined().use { arena ->
            val seg = arena.allocate(requiredBytes)
            MemorySegment.copy(bgra, 0, seg, ValueLayout.JAVA_BYTE, 0L, requiredBytes.toInt())
            mhSetIconBgraSized.invokeExact(win, size, seg, width, height) as Int
        }
    }

    fun getPlacement(win: MemorySegment): NativePlacement = Arena.ofConfined().use { arena ->
        val seg = arena.allocate(DcompAbi.WINDOW_PLACEMENT_LAYOUT)
        seg.set(ValueLayout.JAVA_INT, 0L, DcompAbi.WINDOW_PLACEMENT_LAYOUT.byteSize().toInt())
        val res = mhGetPlacement.invokeExact(win, seg) as Int
        checkOk(res, "dcomp_window_get_placement")
        NativePlacement(
            x = seg.get(ValueLayout.JAVA_INT, 4L),
            y = seg.get(ValueLayout.JAVA_INT, 8L),
            width = seg.get(ValueLayout.JAVA_INT, 12L),
            height = seg.get(ValueLayout.JAVA_INT, 16L),
            mode = seg.get(ValueLayout.JAVA_INT, 20L),
        )
    }

    fun setPlacement(win: MemorySegment, placement: NativePlacement): Int = Arena.ofConfined().use { arena ->
        val seg = arena.allocate(DcompAbi.WINDOW_PLACEMENT_LAYOUT)
        seg.set(ValueLayout.JAVA_INT, 0L, DcompAbi.WINDOW_PLACEMENT_LAYOUT.byteSize().toInt())
        seg.set(ValueLayout.JAVA_INT, 4L, placement.x)
        seg.set(ValueLayout.JAVA_INT, 8L, placement.y)
        seg.set(ValueLayout.JAVA_INT, 12L, placement.width)
        seg.set(ValueLayout.JAVA_INT, 16L, placement.height)
        seg.set(ValueLayout.JAVA_INT, 20L, placement.mode)
        mhSetPlacement.invokeExact(win, seg) as Int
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
        repeat(3) {
            Arena.ofConfined().use { arena ->
                val outChars = arena.allocate(ValueLayout.JAVA_INT)
                val res1 = mhClipboardGetText.invokeExact(win, MemorySegment.NULL, 0, outChars) as Int
                if (res1 == DcompAbi.ERR_NOT_FOUND) return null
                if (res1 != DcompAbi.OK) return null
                val probed = outChars.get(ValueLayout.JAVA_INT, 0L)
                if (probed < 0) return null
                if (probed == 0) return ""
                val cap = probed.toLong() + 1L
                val buf = arena.allocate(cap * 2L, 2L)
                val res2 = mhClipboardGetText.invokeExact(win, buf, cap.toInt(), outChars) as Int
                when (res2) {
                    DcompAbi.OK -> {
                        val actual = outChars.get(ValueLayout.JAVA_INT, 0L).coerceIn(0, probed)
                        return readUtf16(buf, actual)
                    }
                    DcompAbi.ERR_BUFFER_TOO_SMALL -> {
                        // Another process replaced clipboard with longer text between calls; retry.
                    }
                    else -> return null
                }
            }
        }
        return null
    }

    fun clipboardSetText(win: MemorySegment, text: String): Int = Arena.ofConfined().use { arena ->
        val seg = allocateUtf16(arena, text)
        mhClipboardSetText.invokeExact(win, seg, text.length) as Int
    }

    fun openUri(uri: String): Int = Arena.ofConfined().use { arena ->
        mhOpenUri.invokeExact(allocateUtf16(arena, uri)) as Int
    }

    fun getHwnd(win: MemorySegment): Long = mhGetHwnd.invokeExact(win) as Long
    fun getWheelScrollLines(): Int = mhGetWheelScrollLines.invokeExact() as Int
    fun bringToFront(win: MemorySegment, activationToken: String? = null): Boolean = Arena.ofConfined().use { arena ->
        val tokenSeg = if (!activationToken.isNullOrEmpty()) allocateUtf16(arena, activationToken) else MemorySegment.NULL
        (mhBringToFront.invokeExact(win, tokenSeg) as Int) != 0
    }
    fun getDecorationMode(win: MemorySegment): Int = mhGetDecorationMode.invokeExact(win) as Int
    fun isConfigured(win: MemorySegment): Boolean = (mhIsConfigured.invokeExact(win) as Int) != 0
    fun setActiveGesture(win: MemorySegment, isTouch: Boolean, id: Int) { mhSetActiveGesture.invokeExact(win, if (isTouch) 1 else 0, id) }
    fun beginMove(win: MemorySegment) { mhBeginMove.invokeExact(win) }
    fun beginResize(win: MemorySegment, edge: Int) { mhBeginResize.invokeExact(win, edge) }
    fun showWindowMenu(win: MemorySegment, xPx: Int, yPx: Int) { mhShowWindowMenu.invokeExact(win, xPx, yPx) }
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

    fun synthCreate(win: MemorySegment, width: Int, height: Int): MemorySegment = Arena.ofConfined().use { arena ->
        val out = arena.allocate(ValueLayout.ADDRESS)
        val res = mhSynthCreate.invokeExact(win, width, height, out) as Int
        checkOk(res, "dcomp_synth_underlay_create")
        out.get(ValueLayout.ADDRESS, 0L)
    }

    fun synthDestroy(synth: MemorySegment) { mhSynthDestroy.invokeExact(synth) }
    fun synthGetSwapchain(synth: MemorySegment): Long = mhSynthGetSwapchain.invokeExact(synth) as Long
    fun synthResize(synth: MemorySegment, width: Int, height: Int): Int = mhSynthResize.invokeExact(synth, width, height) as Int
    fun synthRenderFrame(synth: MemorySegment, phaseSeconds: Float): Int = mhSynthRenderFrame.invokeExact(synth, phaseSeconds) as Int
    fun synthGetPresentCount(synth: MemorySegment): Long = mhSynthGetPresentCount.invokeExact(synth) as Long

    fun syntheticUnderlay(synth: MemorySegment): dev.composedcomp.SyntheticUnderlayNative =
        object : dev.composedcomp.SyntheticUnderlayNative {
            override fun swapChain(): Long = synthGetSwapchain(synth)
            override fun presentCount(): Long = synthGetPresentCount(synth)
            override fun resize(widthPx: Int, heightPx: Int): Int = synthResize(synth, widthPx, heightPx)
            override fun renderFrame(phaseSeconds: Float): Int = synthRenderFrame(synth, phaseSeconds)
            override fun destroy() = synthDestroy(synth)
        }

    private class EventUpcallBridge(private val callback: (NativeEventData) -> Unit) {
        @Suppress("unused")
        fun invoke(userData: MemorySegment, eventPtr: MemorySegment) {
            try {
                if (eventPtr == MemorySegment.NULL) return
                val ev = eventPtr.reinterpret(DcompAbi.EVENT_LAYOUT.byteSize())
                callback(
                    NativeEventData(
                        type = ev.get(ValueLayout.JAVA_INT, 0L),
                        modifiers = ev.get(ValueLayout.JAVA_INT, 4L),
                        buttonsMask = ev.get(ValueLayout.JAVA_INT, 8L),
                        i0 = ev.get(ValueLayout.JAVA_INT, 12L),
                        i1 = ev.get(ValueLayout.JAVA_INT, 16L),
                        i2 = ev.get(ValueLayout.JAVA_INT, 20L),
                        i3 = ev.get(ValueLayout.JAVA_INT, 24L),
                        flags = ev.get(ValueLayout.JAVA_INT, 28L),
                        f0 = ev.get(ValueLayout.JAVA_FLOAT, 32L),
                        f1 = ev.get(ValueLayout.JAVA_FLOAT, 36L),
                        f2 = ev.get(ValueLayout.JAVA_FLOAT, 40L),
                        f3 = ev.get(ValueLayout.JAVA_FLOAT, 44L),
                        timestampMs = ev.get(ValueLayout.JAVA_LONG, 48L),
                        reserved = ev.get(ValueLayout.JAVA_LONG, 56L),
                    )
                )
            } catch (t: Throwable) {
                System.err.println("[compose-dcomp] Uncaught exception at native event upcall boundary: ${t.stackTraceToString()}")
            }
        }
    }

    private class SyncResizeUpcallBridge(private val callback: (Int, Int, Float) -> Unit) {
        @Suppress("unused")
        fun invoke(userData: MemorySegment, widthPx: Int, heightPx: Int, dpiScale: Float) {
            try {
                callback(widthPx, heightPx, dpiScale)
            } catch (t: Throwable) {
                System.err.println("[compose-dcomp] Uncaught exception at native sync-resize upcall boundary: ${t.stackTraceToString()}")
            }
        }
    }

    private class ImeUpcallBridge(
        private val callback: (NativeImeUpdateData) -> Unit,
    ) {
        @Suppress("unused")
        fun invoke(userData: MemorySegment, updatePtr: MemorySegment) {
            try {
                if (updatePtr == MemorySegment.NULL) return
                val u = updatePtr.reinterpret(DcompAbi.IME_UPDATE_LAYOUT.byteSize())
                val flags = u.get(ValueLayout.JAVA_INT, 4L)
                val sessionId = u.get(ValueLayout.JAVA_LONG, 8L)
                val commitPtr = u.get(ValueLayout.ADDRESS, 16L)
                val commitLen = u.get(ValueLayout.JAVA_INT, 24L).coerceIn(0, 1_048_576)
                val deleteBefore = u.get(ValueLayout.JAVA_INT, 28L).coerceAtLeast(0)
                val preeditPtr = u.get(ValueLayout.ADDRESS, 32L)
                val preeditLen = u.get(ValueLayout.JAVA_INT, 40L).coerceIn(0, 1_048_576)
                val deleteAfter = u.get(ValueLayout.JAVA_INT, 44L).coerceAtLeast(0)
                val cursorStart = u.get(ValueLayout.JAVA_INT, 48L)
                val cursorEnd = u.get(ValueLayout.JAVA_INT, 52L)

                val commitText = if (commitLen > 0 && commitPtr != MemorySegment.NULL) {
                    readUtf16(commitPtr.reinterpret(commitLen.toLong() * 2L), commitLen)
                } else {
                    ""
                }
                val preeditText = if (preeditLen > 0 && preeditPtr != MemorySegment.NULL) {
                    readUtf16(preeditPtr.reinterpret(preeditLen.toLong() * 2L), preeditLen)
                } else {
                    ""
                }

                callback(
                    NativeImeUpdateData(
                        flags = flags,
                        sessionId = sessionId,
                        commitText = commitText,
                        preeditText = preeditText,
                        deleteBeforeU16 = deleteBefore,
                        deleteAfterU16 = deleteAfter,
                        preeditCursorStart = cursorStart,
                        preeditCursorEnd = cursorEnd,
                    )
                )
            } catch (t: Throwable) {
                System.err.println("[compose-dcomp] Uncaught exception at native IME upcall boundary: ${t.stackTraceToString()}")
            }
        }
    }

    companion object {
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

        internal fun currentArchTag(): String {
            val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
            val osTag = if (os.contains("linux")) "linux" else "windows"
            val arch = System.getProperty("os.arch", "amd64").lowercase(Locale.ROOT)
            val cpuTag = if (arch.contains("aarch64") || arch.contains("arm64")) "arm64" else "x64"
            return "$osTag-$cpuTag"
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
            val archTag = currentArchTag()
            val resourcePath = "/natives/$archTag/$libName"

            // 1. Prefer packaged classpath resource (content-hashed cache dir with full SHA-256 verification)
            DcompNative::class.java.getResourceAsStream(resourcePath)?.use { input ->
                val bytes = input.readAllBytes()
                val expectedDigest = MessageDigest.getInstance("SHA-256").digest(bytes)
                val sha = expectedDigest.joinToString("") { "%02x".format(it) }.take(16)
                val baseCache = if (isWin) {
                    System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                        ?.let { Path.of(it, "compose-dcomp", "natives", "$archTag-$sha") }
                        ?: Path.of(System.getProperty("java.io.tmpdir"), "compose-dcomp-natives", "$archTag-$sha")
                } else {
                    val xdg = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
                    val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() }
                    val user = System.getProperty("user.name", "user").replace(Regex("[^A-Za-z0-9._-]"), "_")
                    when {
                        xdg != null -> Path.of(xdg, "compose-dcomp", "natives", "$archTag-$sha")
                        home != null -> Path.of(home, ".cache", "compose-dcomp", "natives", "$archTag-$sha")
                        else -> Path.of(System.getProperty("java.io.tmpdir"), "compose-dcomp-natives-$user", "$archTag-$sha")
                    }
                }
                if (!isWin) {
                    val ownerDirAttr = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
                    try {
                        Files.createDirectories(baseCache, ownerDirAttr)
                        Files.setPosixFilePermissions(baseCache, PosixFilePermissions.fromString("rwx------"))
                    } catch (_: UnsupportedOperationException) {
                        Files.createDirectories(baseCache)
                    }
                } else {
                    Files.createDirectories(baseCache)
                }
                val out = baseCache.resolve(libName)
                val cachedValid = Files.isRegularFile(out) &&
                    Files.size(out) == bytes.size.toLong() &&
                    MessageDigest.isEqual(
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(out)),
                        expectedDigest,
                    )
                if (!cachedValid) {
                    val tmp = Files.createTempFile(baseCache, "dcomp_host_", ".tmp")
                    try {
                        Files.write(tmp, bytes)
                        if (!isWin) {
                            try {
                                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rwx------"))
                            } catch (_: UnsupportedOperationException) {
                            }
                        }
                        Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        Files.deleteIfExists(tmp)
                    }
                }
                return out.toAbsolutePath()
            }

            // 2. Local development build locations
            val devCandidates = listOf(
                Path.of("native/build/$libName"),
                Path.of("../native/build/$libName"),
            )
            for (c in devCandidates) {
                if (Files.isRegularFile(c)) return c.toAbsolutePath()
            }
            error(
                "Could not locate $libName (checked resource '$resourcePath' and local native/build/). " +
                    "Set -Dcompose.dcomp.native.path=<path> or build native/ first."
            )
        }

        private fun allocateUtf16(arena: Arena, text: String): MemorySegment {
            val bytes = (text + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
            val seg = arena.allocate(bytes.size.toLong(), 2L)
            MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0L, bytes.size)
            return seg
        }

        private fun readUtf16(seg: MemorySegment, charCount: Int): String {
            if (charCount <= 0) return ""
            val bytes = ByteArray(charCount * 2)
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, bytes, 0, bytes.size)
            return String(bytes, StandardCharsets.UTF_16LE)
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
