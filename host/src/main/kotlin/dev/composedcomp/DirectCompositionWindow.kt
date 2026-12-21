package dev.composedcomp

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.LocalSystemTheme
import androidx.compose.ui.SystemTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.DefaultArchitectureComponentsOwner
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformOutOfFrameExecutor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.TaskDispatchers
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.input.PlatformTextInputService
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.composedcomp.internal.ComposeStartupPreloader
import dev.composedcomp.internal.DcompAbi
import dev.composedcomp.internal.DcompNative
import dev.composedcomp.internal.NativeEventData
import dev.composedcomp.internal.NativeImeBackend
import dev.composedcomp.internal.NativeImeController
import dev.composedcomp.internal.NativeImeStateData
import dev.composedcomp.internal.NativePlacement
import dev.composedcomp.internal.ScenePointers
import dev.composedcomp.internal.SkikoD3D12SurfaceHost
import dev.composedcomp.internal.UiWindowMutationQueue
import dev.composedcomp.internal.Win32InputTranslator
import dev.composedcomp.internal.Win32OutOfFrameExecutor
import dev.composedcomp.internal.Win32UiDispatcher
import dev.composedcomp.internal.HostTermination
import dev.composedcomp.internal.WindowArchitectureComponents
import dev.composedcomp.internal.WindowNativeWork
import dev.composedcomp.internal.WindowLostException
import dev.composedcomp.internal.pumpUiThreadUntil
import java.util.concurrent.locks.LockSupport
import sun.misc.Signal
import dev.composedcomp.internal.WindowVisibilityCoordinator
import dev.composedcomp.internal.sendKeyEvent
import dev.composedcomp.shims.Win32ClipText
import dev.composedcomp.shims.Win32PointerIcon
import dev.composedcomp.shims.Win32RuntimeHooks
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skiko.MainUIDispatcher
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val activeHostWindowGate = AtomicBoolean(false)

/**
 * Diagnostics summary returned when [runDirectCompositionWindow] exits cleanly.
 */
public data class DirectCompositionRunResult(
    public val composePresentCount: Long,
    public val syncResizeCount: Long,
    public val debugErrorCount: Int,
    public val liveObjectCount: Int,
    public val adapterName: String,
    public val isWarpAdapter: Boolean,
    public val frameTimestampsNanos: List<Long>,
    public val debugLayerActive: Boolean = false,
    public val dxgiDebugAvailable: Boolean = false,
    /**
     * The reason of the last close request delivered to `onCloseRequest` before the window closed; null when it closed
     * without one ([DirectCompositionWindowState.close] on the app's own, or the UI thread's message loop told to quit).
     */
    public val closeReason: DirectCompositionCloseReason? = null,
)

/**
 * Scope available inside a DirectComposition window's Compose content tree.
 */
public interface DirectCompositionWindowScope {
    public val windowState: DirectCompositionWindowState

    /**
     * Creates a hardware DirectComposition visual plane behind ([CompositionPlaneLayer.Underlay])
     * or above ([CompositionPlaneLayer.Overlay]) the Compose visual.
     */
    public fun createPlane(
        layer: CompositionPlaneLayer = CompositionPlaneLayer.Underlay,
        zOrder: Int = 0,
    ): CompositionPlane

    /**
     * Creates a built-in D3D12/DXGI synthetic underlay surface (independent command queue & swapchain)
     * useful for demos and multi-plane verification.
     */
    public fun createSyntheticUnderlay(widthPx: Int, heightPx: Int): SyntheticUnderlaySurface

    /**
     * Triggers full graphics device & swapchain recreation (also invoked automatically on
     * `DXGI_ERROR_DEVICE_REMOVED` / `DXGI_ERROR_DEVICE_RESET`).
     */
    public fun recreateGraphics(preferWarp: Boolean = false)

    /**
     * Registers callbacks invoked around D3D12/DXGI/DirectComposition graphics recreation.
     * [onBeforeRelease] runs before the old D3D12 device is destroyed so device-dependent swapchains
     * can be closed with zero leaks; [onAfterRecreate] runs once the new device is ready.
     */
    public fun addGraphicsLifecycleListener(
        onBeforeRelease: () -> Unit = {},
        onAfterRecreate: () -> Unit = {},
    ): AutoCloseable

    /**
     * Registers a listener invoked after D3D12/DXGI/DirectComposition graphics are recreated.
     */
    public fun addOnGraphicsRecreatedListener(listener: () -> Unit): AutoCloseable

    /**
     * Reads UTF-16 plain text from the Win32 system clipboard (`null` if clipboard has no text).
     */
    public fun getClipboardText(): String?

    /**
     * Writes UTF-16 plain text to the Win32 system clipboard.
     */
    public fun setClipboardText(text: String)

    /**
     * Returns the current client area rectangle in screen physical pixels (`[left, top, right, bottom]`).
     */
    public fun getClientRectScreenPx(): IntArray

    /**
     * Runs [block] on the single Win32 UI thread (immediately if already on it, otherwise queued).
     */
    public fun runOnUiThread(block: () -> Unit)

    /**
     * Initiates an interactive OS/compositor window drag-move from the current pointer press
     * (Win32 `WM_NCLBUTTONDOWN`/`HTCAPTION`, Wayland `xdg_toplevel_move`).
     */
    public fun startWindowMove()

    /**
     * Initiates an interactive OS/compositor window resize along [edge] from the current pointer press
     * (Win32 `WM_NCLBUTTONDOWN`/`HT*`, Wayland `xdg_toplevel_resize`).
     */
    public fun startWindowResize(edge: WindowResizeEdge)

    /**
     * Opens the native OS/compositor window menu at client coordinates ([xPx], [yPx])
     * (Win32 `GetSystemMenu` + `TrackPopupMenu`, Wayland `xdg_toplevel_show_window_menu`).
     */
    public fun showWindowMenu(xPx: Int, yPx: Int)

    /**
     * Dispatches a synthetic [KeyEvent] synchronously into the Compose scene's focused element.
     *
     * Must be called on the native UI thread (use [runOnUiThread] or `Dispatchers.Main` from
     * background threads so callers can guard injected events against native key events).
     * Returns whether Compose consumed the event.
     */
    public fun sendKeyEvent(event: KeyEvent): Boolean

    /**
     * Requests the window to commit its compositor surface / visual tree (`IDCompositionDevice::Commit`
     * on Windows; `wl_surface_commit` + flush on Wayland) without forcing a Compose redraw when
     * Compose UI is static. Safe to call from any thread (e.g. an external `mpv` Wayland video surface).
     */
    public fun requestCommit()

    /**
     * Registers a listener invoked on the UI thread after every successful parent compositor commit
     * (both actually drawn Compose frames and bare [requestCommit] commits when Compose UI is static).
     *
     * Inspect `telemetry.composePresentCount`/`lastFrameNanos` versus `telemetry.parentCommitCount`/
     * `lastCommitNanos` to distinguish drawn frames from bare commits. Returns an [AutoCloseable] to unregister.
     */
    public fun addOnFramePresentedListener(listener: (FrameTelemetry) -> Unit): AutoCloseable

    /**
     * Raw platform window handle: Win32 `HWND` on Windows, or `wl_surface*` on Linux Wayland.
     */
    @UnsafeNativeHandleApi
    public val hwnd: Long

    /**
     * Raw native display handle (`wl_display*` on Linux Wayland; `0` on Windows).
     */
    @UnsafeNativeHandleApi
    public val nativeDisplayHandle: Long

    /**
     * Raw native surface handle (`wl_surface*` on Linux Wayland; `HWND` on Windows).
     */
    @UnsafeNativeHandleApi
    public val nativeSurfaceHandle: Long

    /**
     * Raw unwrapped `ID3D12Device*` pointer suitable for external renderers (e.g. `libmpv`) on Windows (`0` on Linux).
     */
    @UnsafeNativeHandleApi
    public val d3d12DeviceHandle: Long

    /**
     * Raw `ID3D12CommandQueue*` pointer on Windows (`0` on Linux).
     */
    @UnsafeNativeHandleApi
    public val d3d12CommandQueueHandle: Long
}

private class Win32WindowInfo : WindowInfo {
    override var isWindowFocused: Boolean by mutableStateOf(false)
    override var containerSize: IntSize by mutableStateOf(IntSize.Zero)
    override var containerDpSize: DpSize by mutableStateOf(DpSize.Zero)
    override var keyboardModifiers: PointerKeyboardModifiers by mutableStateOf(PointerKeyboardModifiers())
}

private class Win32DpiViewConfiguration(
    private val densityProvider: () -> Float,
    private val doubleClickTimeoutProvider: () -> Long,
) : ViewConfiguration {
    override val longPressTimeoutMillis: Long get() = 500L
    override val doubleTapTimeoutMillis: Long get() = doubleClickTimeoutProvider()
    override val doubleTapMinTimeMillis: Long get() = 40L
    override val touchSlop: Float get() = 18f * densityProvider()
}

private class Win32HostClipboard(
    private val getText: () -> String?,
    private val setText: (String) -> Unit,
) : Clipboard {
    override suspend fun getClipEntry(): ClipEntry? =
        getText()?.let { ClipEntry(Win32ClipText(it)) }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val text = when (val v = clipEntry?.nativeClipEntry) {
            is Win32ClipText -> v.text
            is CharSequence -> v.toString()
            else -> ""
        }
        setText(text)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override val nativeClipboard: Any
        get() = this
}

internal fun validateAndNormalizeUri(raw: String): String {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "URI must not be blank" }
    val parsed = try {
        URI(trimmed)
    } catch (e: URISyntaxException) {
        throw IllegalArgumentException("Invalid URI syntax: $raw", e)
    }
    require(parsed.isAbsolute) { "URI must include an explicit scheme: $raw" }
    val scheme = parsed.scheme?.lowercase(Locale.ROOT)
    require(scheme == "http" || scheme == "https" || scheme == "mailto") {
        "Unsupported URI scheme '$scheme'; only http, https, and mailto are allowed"
    }
    return parsed.toASCIIString()
}

private class Win32HostUriHandler(
    private val native: DcompNative,
    private val isLinux: Boolean,
) : UriHandler {
    override fun openUri(uri: String) {
        val validated = validateAndNormalizeUri(uri)
        if (isLinux) {
            // Launch xdg-open via ProcessBuilder (JDK posix_spawn + reaper avoids native fork() inside JVM)
            ProcessBuilder("xdg-open", validated)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } else {
            native.openUri(validated)
        }
    }
}

private class Win32HostPlatformContext(
    override val windowInfo: WindowInfo,
    override val clipboard: Clipboard,
    override val uriHandler: UriHandler,
    override val outOfFrameExecutor: PlatformOutOfFrameExecutor,
    private val imeController: NativeImeController,
    densityProvider: () -> Float,
    doubleClickTimeoutProvider: () -> Long,
    private val onSetCursorId: (Int) -> Unit,
) : PlatformContext {
    // One owner per window, as AWT's ComposeContainer does, so back navigation (and
    // lifecycle/view-model/saved-state ownership) is not shared across windows.
    val architectureComponents = WindowArchitectureComponents()
    override val architectureComponentsOwner: DefaultArchitectureComponentsOwner
        get() = architectureComponents.owner

    fun sendKeyEvent(scene: ComposeScene, event: KeyEvent): Boolean =
        scene.sendKeyEvent(event, architectureComponents.backInput, imeController::cancelPreedit)

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override val textInputService: PlatformTextInputService
        get() = imeController.legacyTextInputService

    override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing =
        imeController.startInputMethod(request)

    override val taskDispatchers: TaskDispatchers = object : TaskDispatchers {
        override val Default: CoroutineDispatcher = Dispatchers.Default
        override val IO: CoroutineDispatcher = Dispatchers.IO
    }

    override val inputModeManager: InputModeManager = object : InputModeManager {
        override var inputMode: InputMode by mutableStateOf(InputMode.Keyboard)
        override fun requestInputMode(inputMode: InputMode): Boolean {
            this.inputMode = inputMode
            return true
        }
    }

    override val viewConfiguration: ViewConfiguration =
        Win32DpiViewConfiguration(densityProvider, doubleClickTimeoutProvider)

    override val fontFamilyResolver: FontFamily.Resolver = createFontFamilyResolver()

    override val isWindowTransparent: Boolean = true

    override fun setPointerIcon(pointerIcon: PointerIcon) {
        val cursorId = when (pointerIcon) {
            is Win32PointerIcon -> pointerIcon.cursorId
            PointerIcon.Text -> Win32RuntimeHooks.CURSOR_IBEAM
            PointerIcon.Hand -> Win32RuntimeHooks.CURSOR_HAND
            PointerIcon.Crosshair -> Win32RuntimeHooks.CURSOR_CROSS
            else -> Win32RuntimeHooks.CURSOR_ARROW
        }
        onSetCursorId(cursorId)
    }
}

/**
 * Verifies at startup that `:shims` preceded upstream `ui-desktop` / `foundation-desktop` / `skiko-awt`
 * on the runtime classpath so AWT/Swing cannot be silently loaded.
 */
private fun verifyZeroAwtShimsActive(dispatcher: Win32UiDispatcher) {
    check(PointerIcon.Default is Win32PointerIcon) {
        "compose-dcomp zero-AWT shims are not active on the runtime classpath (PointerIcon.Default=${PointerIcon.Default::class.java.name}). " +
            "Ensure the ':shims' JAR precedes 'ui-desktop' and 'foundation-desktop' on the JVM classpath."
    }
    check(MainUIDispatcher === dispatcher) {
        "compose-dcomp MainUIDispatcher shim is shadowed on the runtime classpath (got ${MainUIDispatcher::class.java.name}). " +
            "Ensure the ':shims' JAR precedes 'skiko-awt' on the JVM classpath."
    }
    val postDelayed = try {
        val cls = Class.forName("androidx.compose.ui.Actuals_desktopKt")
        cls.getDeclaredMethod("getPostDelayedDispatcher").invoke(null)
    } catch (t: Throwable) {
        error("Failed to verify Actuals_desktopKt zero-AWT shim: ${t.message}")
    }
    check(postDelayed === dispatcher) {
        "compose-dcomp Actuals_desktopKt (CMP-10678) shim is shadowed on the runtime classpath (got $postDelayed). " +
            "Ensure the ':shims' JAR precedes 'ui-desktop' on the JVM classpath."
    }
}

/**
 * Creates and runs a standalone, zero-AWT Win32 + DirectComposition + Skiko D3D12 window
 * hosting Compose Multiplatform on the calling thread (which becomes the dedicated Win32 UI thread).
 *
 * Currently supports one active window per JVM process (sequential calls are supported).
 *
 * Returns a [DirectCompositionRunResult] once the window closes and all GPU/COM/DComp resources
 * have been deterministically torn down.
 *
 * [onCloseRequest] is called on the UI thread when the window should close: the user asked
 * ([DirectCompositionCloseReason.User]), the window was lost ([DirectCompositionCloseReason.WindowLost]) or the host
 * failed while running ([DirectCompositionCloseReason.Failure]). The window and the UI thread stay until the app calls
 * [DirectCompositionWindowState.close]. Failures while the window opens are thrown instead.
 *
 * On Windows, when the session ends (logoff, shutdown, restart: `WM_ENDSESSION`), the JVM is ended as for `SIGTERM`
 * (shutdown hooks, or the app's own `TERM` handler) while the UI thread keeps running its tasks, as AWT does. The UI
 * thread then never returns to the window: an app that handles `TERM` itself (`sun.misc.Signal.handle`) must end the
 * JVM from it (`System.exit`, `Runtime.halt`); closing the window alone leaves the process waiting until Windows ends it.
 */
public fun runDirectCompositionWindow(
    state: DirectCompositionWindowState = DirectCompositionWindowState(),
    config: DirectCompositionConfig = DirectCompositionConfig(),
    exceptionHandler: DirectCompositionExceptionHandler = DirectCompositionExceptionHandler.Default,
    recordFrameTimestamps: Boolean = false,
    onFramePresented: ((FrameTelemetry) -> Unit)? = null,
    onCloseRequest: (DirectCompositionCloseReason) -> Unit = { state.close() },
    onReady: ((DirectCompositionWindowScope) -> Unit)? = null,
    content: @Composable DirectCompositionWindowScope.() -> Unit,
): DirectCompositionRunResult {
    check(activeHostWindowGate.compareAndSet(false, true)) {
        "Another DirectComposition window is already active in this JVM process. " +
            "compose-dcomp currently supports one active window at a time (sequential windows are supported)."
    }

    var native: DcompNative? = null
    var globalInitDone = false
    var winHandle: MemorySegment? = null
    var callbackArena: Arena? = null
    var loopArena: Arena? = null

    // Native work for the window (draws, commits, window requests, events) runs on the UI thread, which owns this
    // flag: false once the window is lost or failed (or torn down). Other threads read it, never set it.
    val nativeWork = WindowNativeWork()
    // Waking the window is the one native call from any thread: it's serialized with the window's destruction.
    val wakeLock = Any()
    var wakeOpen = false

    val running = AtomicBoolean(true)
    val shouldClose = AtomicBoolean(false)
    val fatalError = AtomicReference<Throwable?>(null)
    var loopStarted = false
    var closeReason: DirectCompositionCloseReason? = null
    var sessionEnding = false
    val uiThread = Thread.currentThread()
    val dirtyCompose = AtomicBoolean(true)
    val dirtyVisuals = AtomicBoolean(true)
    val isMinimized = AtomicBoolean(false)
    val isVisible = AtomicBoolean(false)

    var frameSlotAcquired = false
    var frameWaitStartNanos = 0L
    var inRenderFrame = false
    var inPrepareLayout = false
    var inPrepareDraw = false
    var inSyncResize = false
    var inModalSizeMove = false
    var sceneDispatchDepth = 0
    var nativeCallbackDepth = 0
    var inFlushSafeWork = false
    var pendingResize: Triple<Int, Int, Float>? = null
    var mouseEntered = false
    var lastMousePos = Offset.Zero
    var currentDpiScale = 1f
    var currentPreferWarp = config.preferWarp
    var consecutiveDeviceLost = 0
    var syncResizeCount = 0L
    var composePresentCount = 0L
    var parentCommitCount = 0L
    var lastFrameNanos = 0L
    var lastCommitNanos = 0L
    var debugLayerActive = false
    var dxgiDebugAvailable = false
    var debugErrors = 0
    var liveObjects = 0
    val frameTimestamps = if (recordFrameTimestamps) ArrayList<Long>(2048) else null
    val scenePointers = ScenePointers()

    val trackedPlanes = CopyOnWriteArrayList<NativeCompositionPlane>()
    val trackedSynths = nativeWork.synths
    val graphicsBeforeReleaseListeners = CopyOnWriteArrayList<() -> Unit>()
    val graphicsRecreatedListeners = CopyOnWriteArrayList<() -> Unit>()
    val framePresentedListeners = CopyOnWriteArrayList<(FrameTelemetry) -> Unit>()
    var currentDoubleClickTimeoutMs = 400L

    var skikoHost: SkikoD3D12SurfaceHost? = null
    var frameRecomposer: FrameRecomposer? = null
    var hostPlatformContext: Win32HostPlatformContext? = null
    var scene: ComposeScene? = null
    var outOfFrameExecutor: Win32OutOfFrameExecutor? = null
    var dispatcher: Win32UiDispatcher? = null
    var adapterName = ""
    var isWarp = false

    val prevUiDispatcher = Win32RuntimeHooks.uiDispatcher
    val prevIsOnUiThread = Win32RuntimeHooks.isOnUiThread
    val prevClipGet = Win32RuntimeHooks.clipboardGetText
    val prevClipSet = Win32RuntimeHooks.clipboardSetText
    val prevWheelLines = Win32RuntimeHooks.wheelScrollLinesProvider
    var hooksInstalled = false

    val safeHandleException: (Throwable) -> Unit = { throwable ->
        if (fatalError.get() !== throwable) {
            try {
                exceptionHandler.onException(throwable)
            } catch (nested: Throwable) {
                System.err.println("[compose-dcomp] Exception inside exceptionHandler: ${nested.stackTraceToString()}")
            }
        }
    }

    fun safeWakeWindow() {
        synchronized(wakeLock) {
            if (!wakeOpen) return
            val n = native
            val wh = winHandle
            if (n != null && wh != null) {
                n.wakeWindow(wh)
            }
        }
    }

    // Host failures once the loop runs, and the window's end: delivered as close requests (HostTermination).
    val termination = HostTermination(
        onException = safeHandleException,
        stopNativeWork = nativeWork::stop,
        wake = {
            safeWakeWindow()
            LockSupport.unpark(uiThread)
        },
    )

    try {
        val loadedNative = DcompNative.load(config.nativeLibraryPath)
        native = loadedNative
        val initFlags =
            (if (config.enableDebugLayer) DcompAbi.INIT_FLAG_DEBUG_LAYER else 0) or
            (if (config.preferWarp) DcompAbi.INIT_FLAG_PREFER_WARP else 0)
        val initRes = loadedNative.globalInit(initFlags)
        check(initRes == DcompAbi.OK) { "dcomp_global_init failed: ${DcompAbi.resultName(initRes)}" }
        globalInitDone = true

        // Launch DXGI + D3D12 device/queue/fence creation asynchronously on a native worker thread,
        // and simultaneously pre-load Skiko native + DirectWrite FontMgr + framework classes across cores.
        loadedNative.prewarmD3D12Async(initFlags)
        ComposeStartupPreloader.startAsync()
        if (config.enableDebugLayer) {
            loadedNative.resetDebugErrorCount()
        }

        // Initialize Compose UI runtime on the UI thread IN PARALLEL with background D3D12 + Skiko/FontMgr warmup.
        registerSkikoComposeImplementation()

        val uiDispatcher = Win32UiDispatcher(
            uiThreadId = Thread.currentThread().threadId(),
            // The unpark wakes the UI thread once the window is lost (pumpUiThreadUntil); harmless otherwise.
            wakeWindow = { safeWakeWindow(); LockSupport.unpark(uiThread) },
        )
        dispatcher = uiDispatcher
        nativeWork.dispatcher = uiDispatcher

        // On the UI thread, as the window's clipboard messages (WM_DESTROYCLIPBOARD) are handled there.
        val safeClipboardGet: () -> String? = {
            uiDispatcher.callOnUiThread(null) {
                if (nativeWork.isLive) winHandle?.let { loadedNative.clipboardGetText(it) } else null
            }
        }
        val safeClipboardSet: (String) -> Unit = { text ->
            uiDispatcher.callOnUiThread(Unit) {
                if (nativeWork.isLive) winHandle?.let { loadedNative.clipboardSetText(it, text) }
            }
        }

        // Set hooksInstalled BEFORE mutating any hook so even a failed attach restores prior hooks in finally.
        hooksInstalled = true
        Win32RuntimeHooks.isOnUiThread = { uiDispatcher.isOnUiThread() }
        Win32RuntimeHooks.clipboardGetText = safeClipboardGet
        Win32RuntimeHooks.clipboardSetText = safeClipboardSet
        Win32RuntimeHooks.wheelScrollLinesProvider = { loadedNative.getWheelScrollLines() }
        // Attach the live UI dispatcher and flush any pre-window Dispatchers.Main work onto it in FIFO order
        Win32RuntimeHooks.attachUiDispatcher(uiDispatcher)

        // Fail fast if upstream Compose/Skiko JARs shadowed our zero-AWT shims
        verifyZeroAwtShimsActive(uiDispatcher)

        val windowInfo = Win32WindowInfo().apply {
            containerSize = IntSize(config.widthDp, config.heightDp)
            containerDpSize = DpSize(config.widthDp.dp, config.heightDp.dp)
            isWindowFocused = false
        }

        val oofe = Win32OutOfFrameExecutor(uiDispatcher, safeHandleException)
        outOfFrameExecutor = oofe

        val mutationQueue = UiWindowMutationQueue(
            isOnUiThread = { uiDispatcher.isOnUiThread() },
            dispatchToUiThread = { task ->
                uiDispatcher.dispatch(kotlin.coroutines.EmptyCoroutineContext, kotlinx.coroutines.Runnable {
                    task()
                })
            },
            isUnsafeNow = { inRenderFrame || inSyncResize || sceneDispatchDepth > 0 },
            isClosed = { !running.get() || shouldClose.get() || !nativeWork.isLive },
            onException = { t ->
                when {
                    // A failed window request while running (SetWindowPos, placement, visibility…) ends the window.
                    loopStarted -> termination.fail(t)
                    fatalError.get() != null -> if (nativeCallbackDepth == 0) throw t
                    else -> safeHandleException(t)
                }
            },
        )
        val visibilityCoordinator = WindowVisibilityCoordinator(
            queue = mutationQueue,
            isClosed = { !running.get() || shouldClose.get() || !nativeWork.isLive },
        )

        val isLinuxHost = System.getProperty("os.name", "").lowercase(Locale.ROOT).contains("linux")
        val imeController = NativeImeController(
            backend = object : NativeImeBackend {
                override fun setImeState(state: NativeImeStateData) {
                    if (nativeWork.isLive) winHandle?.let { loadedNative.setImeState(it, state) }
                }

                override fun resetIme(sessionId: Long) {
                    if (nativeWork.isLive) winHandle?.let { loadedNative.resetIme(it, sessionId) }
                }
            },
            onCompositionDirty = {
                dirtyCompose.set(true)
                safeWakeWindow()
            },
        )
        val platformContext = Win32HostPlatformContext(
            windowInfo = windowInfo,
            clipboard = Win32HostClipboard(safeClipboardGet, safeClipboardSet),
            uriHandler = Win32HostUriHandler(loadedNative, isLinux = isLinuxHost),
            outOfFrameExecutor = oofe,
            imeController = imeController,
            densityProvider = { currentDpiScale },
            doubleClickTimeoutProvider = { currentDoubleClickTimeoutMs },
            onSetCursorId = { cursorId ->
                if (nativeWork.isLive) winHandle?.let { loadedNative.setCursor(it, cursorId) }
            },
        )
        hostPlatformContext = platformContext

        val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
            safeHandleException(throwable)
        }

        val markComposeDirty = {
            dirtyCompose.set(true)
            safeWakeWindow()
        }

        val recomposer = FrameRecomposer(uiDispatcher + coroutineExceptionHandler) {
            markComposeDirty()
        }
        frameRecomposer = recomposer

        val composeScene = CanvasLayersComposeScene(
            frameRecomposer = recomposer,
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            size = IntSize(config.widthDp, config.heightDp),
            platformContext = platformContext,
            invalidateLayout = {
                // Layout invalidations raised synchronously by recomposer.performFrame() are
                // satisfied immediately by composeScene.measureAndLayout() in this same frame.
                if (!inPrepareLayout) {
                    markComposeDirty()
                }
            },
            invalidateDraw = {
                // Draw invalidations raised synchronously by performFrame() / measureAndLayout()
                // are satisfied immediately by composeScene.draw() in this same frame.
                if (!inPrepareLayout && !inPrepareDraw) {
                    markComposeDirty()
                }
            },
        )
        scene = composeScene

        fun placementModeToNative(mode: WindowPlacementMode): Int = when (mode) {
            WindowPlacementMode.Normal -> DcompAbi.PLACEMENT_NORMAL
            WindowPlacementMode.Minimized -> DcompAbi.PLACEMENT_MINIMIZED
            WindowPlacementMode.Maximized -> DcompAbi.PLACEMENT_MAXIMIZED
            WindowPlacementMode.Fullscreen -> DcompAbi.PLACEMENT_FULLSCREEN
        }

        fun nativeToPlacementMode(mode: Int): WindowPlacementMode = when (mode) {
            DcompAbi.PLACEMENT_MINIMIZED -> WindowPlacementMode.Minimized
            DcompAbi.PLACEMENT_MAXIMIZED -> WindowPlacementMode.Maximized
            DcompAbi.PLACEMENT_FULLSCREEN -> WindowPlacementMode.Fullscreen
            else -> WindowPlacementMode.Normal
        }

        fun toSystemTheme(nativeTheme: Int): WindowSystemTheme = when (nativeTheme) {
            DcompAbi.SYSTEM_THEME_DARK -> WindowSystemTheme.Dark
            DcompAbi.SYSTEM_THEME_LIGHT -> WindowSystemTheme.Light
            else -> WindowSystemTheme.Unknown
        }

        @Suppress("DEPRECATION")
        fun toComposeSystemTheme(theme: WindowSystemTheme): SystemTheme = when (theme) {
            WindowSystemTheme.Dark -> SystemTheme.Dark
            WindowSystemTheme.Light -> SystemTheme.Light
            WindowSystemTheme.Unknown -> SystemTheme.Unknown
        }

        val effectiveTitle = if (state.title.isNotEmpty()) state.title else config.title
        val effectiveDarkTitleBar = state.darkTitleBar && config.darkTitleBar
        val effectiveAlwaysOnTop = state.alwaysOnTop || config.alwaysOnTop
        state.syncInitialFlags(darkTitleBar = effectiveDarkTitleBar, alwaysOnTop = effectiveAlwaysOnTop)
        val initialNativePlacement = config.initialPlacement?.let { p ->
            state.updateRequestedPlacementModeOnly(p.mode)
            NativePlacement(p.x, p.y, p.width, p.height, placementModeToNative(p.mode))
        }

        // Claim the prewarmed D3D12 device, create hidden HWND/Wayland surface, apply initialPlacement
        // BEFORE graphics creation so Frame 0 swapchain & Skia surface match final geometry (zero flash!).
        val wh = loadedNative.createWindow(
            widthDp = config.widthDp,
            heightDp = config.heightDp,
            x = config.x,
            y = config.y,
            resizable = config.resizable,
            decorated = config.decorated,
            visible = false, // show ONLY after Frame 0 is presented & committed -> zero flash!
            darkTitlebar = effectiveDarkTitleBar,
            alwaysOnTop = effectiveAlwaysOnTop,
            preferWarp = config.preferWarp,
            debugLayer = config.enableDebugLayer,
            title = effectiveTitle,
            initialPlacement = initialNativePlacement,
        )
        winHandle = wh
        nativeWork.start()
        synchronized(wakeLock) { wakeOpen = true }
        // Fixed for the window's life: handle getters read it from any thread without a native call.
        val windowHwnd = loadedNative.getHwnd(wh)
        if (config.appId.isNotBlank()) {
            loadedNative.setAppId(wh, config.appId)
        }

        fun refreshOsInputSettings() {
            currentDoubleClickTimeoutMs = loadedNative.getDoubleClickTimeMs()
            state.updateDoubleClickTimeoutMillis(currentDoubleClickTimeoutMs)
            val (dblW, dblH) = loadedNative.getDoubleClickSizePx(wh)
            state.updateDoubleClickSizePx(IntSize(dblW, dblH))
        }

        // Query initial OS appearance, double-click metrics, confirmed placement, and decoration mode (SSD vs GNOME CSD)
        state.updateSystemTheme(toSystemTheme(loadedNative.getSystemTheme()))
        state.updateShellTheme(toSystemTheme(loadedNative.getShellTheme()))
        refreshOsInputSettings()
        val initialDecoMode = loadedNative.getDecorationMode(wh)
        state.updateUsesClientSideDecorations(initialDecoMode == DcompAbi.DECORATION_CLIENT_SIDE)
        val initialConfirmedMode = nativeToPlacementMode(loadedNative.getPlacement(wh).mode)
        state.updateConfirmedPlacementModeFromNative(initialConfirmedMode)
        state.updateVisibleFromHost(false)
        debugLayerActive = if (config.enableDebugLayer) loadedNative.isDebugLayerActive(wh) else false

        val cbArena = Arena.ofConfined()
        callbackArena = cbArena
        val lpArena = Arena.ofConfined()
        loopArena = lpArena
        val quitOut = lpArena.allocate(ValueLayout.JAVA_INT)
        val frameReadyOut = lpArena.allocate(ValueLayout.JAVA_INT)

        // Wait for background Skiko DLL + DirectWrite FontMgr prewarm (typically already finished during D3D12 init)
        ComposeStartupPreloader.awaitSkikoReady()

        val host = SkikoD3D12SurfaceHost(loadedNative, wh)
        skikoHost = host
        adapterName = loadedNative.getAdapterName(wh)
        isWarp = host.isWarp
        currentDpiScale = host.dpiScale

        // Reconcile actual monitor DPI and client pixel size before first composition/layout
        if (host.dpiScale != 1f) {
            composeScene.density = Density(host.dpiScale)
        }
        val actualSize = IntSize(host.widthPx, host.heightPx)
        if (composeScene.size != actualSize) {
            composeScene.size = actualSize
        }
        windowInfo.containerSize = actualSize
        windowInfo.containerDpSize = DpSize(
            (host.widthPx / host.dpiScale).dp,
            (host.heightPx / host.dpiScale).dp,
        )
        state.updateNativeMetrics(host.widthPx, host.heightPx, host.dpiScale)
        state.updateAdapterInfo(adapterName, isWarp)
        state.updateSyncResizeCount(0L)
        state.updateTelemetry(
            FrameTelemetry(
                composePresentCount = 0L,
                syncResizeCount = 0L,
                lastFrameNanos = 0L,
                isWarpAdapter = isWarp,
                adapterName = adapterName,
            )
        )

        fun assertOnUiThread(apiName: String) {
            check(uiDispatcher.isOnUiThread()) { "$apiName must be called on the Win32 UI thread" }
        }

        fun runOnUiThreadSafe(block: () -> Unit) {
            if (uiDispatcher.isOnUiThread()) {
                block()
            } else {
                uiDispatcher.dispatch(kotlin.coroutines.EmptyCoroutineContext, kotlinx.coroutines.Runnable { block() })
            }
        }

        fun recoverGraphics(preferWarp: Boolean) {
            assertOnUiThread("recreateGraphics")
            currentPreferWarp = preferWarp
            for (listener in graphicsBeforeReleaseListeners) {
                try {
                    listener()
                } catch (t: Throwable) {
                    safeHandleException(t)
                }
            }
            // A listener may have ended the window (a failed window request).
            if (!nativeWork.isLive) return
            for (p in trackedPlanes) {
                p.resetCachedBounds()
            }
            val res = host.recreateAfterDeviceLost(preferWarp)
            check(res == DcompAbi.OK) { "Failed to recreate graphics backend: ${DcompAbi.resultName(res)}" }
            adapterName = loadedNative.getAdapterName(wh)
            isWarp = host.isWarp
            debugLayerActive = loadedNative.isDebugLayerActive(wh)
            state.updateAdapterInfo(adapterName, isWarp)
            frameSlotAcquired = false
            frameWaitStartNanos = 0L
            dirtyCompose.set(true)
            dirtyVisuals.set(true)
            for (listener in graphicsRecreatedListeners) {
                try {
                    listener()
                } catch (t: Throwable) {
                    safeHandleException(t)
                }
            }
        }

        fun handleDeviceLost(): Boolean {
            consecutiveDeviceLost++
            if (consecutiveDeviceLost > 3) {
                error("Unrecoverable D3D12 device loss after 3 consecutive recovery attempts")
            }
            // Fall back to WARP automatically if repeated hardware TDR occurs
            val useWarp = currentPreferWarp || (consecutiveDeviceLost >= 2)
            recoverGraphics(useWarp)
            return true
        }

        val isWaylandBackend = host.backendType == DcompAbi.BACKEND_WL_EGL

        fun notifyFramePresented(finishNs: Long) {
            composePresentCount++
            parentCommitCount++
            lastFrameNanos = finishNs
            lastCommitNanos = finishNs
            frameTimestamps?.add(finishNs)
            val telemetry = FrameTelemetry(
                composePresentCount = composePresentCount,
                syncResizeCount = syncResizeCount,
                lastFrameNanos = lastFrameNanos,
                isWarpAdapter = isWarp,
                adapterName = adapterName,
                parentCommitCount = parentCommitCount,
                lastCommitNanos = lastCommitNanos,
            )
            state.updateTelemetry(telemetry)
            onFramePresented?.invoke(telemetry)
            for (listener in framePresentedListeners) {
                try {
                    listener(telemetry)
                } catch (t: Throwable) {
                    safeHandleException(t)
                }
            }
        }

        fun notifyBareParentCommit(commitNs: Long) {
            parentCommitCount++
            lastCommitNanos = commitNs
            // Keep composePresentCount, lastFrameNanos, frameTimestamps, and onFramePresented strictly
            // reserved for actually drawn Compose frames while still notifying parent-commit subscribers.
            val telemetry = FrameTelemetry(
                composePresentCount = composePresentCount,
                syncResizeCount = syncResizeCount,
                lastFrameNanos = lastFrameNanos,
                isWarpAdapter = isWarp,
                adapterName = adapterName,
                parentCommitCount = parentCommitCount,
                lastCommitNanos = lastCommitNanos,
            )
            state.updateTelemetry(telemetry)
            for (listener in framePresentedListeners) {
                try {
                    listener(telemetry)
                } catch (t: Throwable) {
                    safeHandleException(t)
                }
            }
        }

        lateinit var flushSafeDeferredWork: () -> Unit

        fun renderComposeFrame(syncInterval: Int) {
            if (inRenderFrame || !running.get() || !nativeWork.isLive) return
            inRenderFrame = true
            try {
                if (!host.hasValidSurfaces()) {
                    recoverGraphics(currentPreferWarp)
                    return
                }
                val now = System.nanoTime()
                try {
                    uiDispatcher.drainDueTasks(safeHandleException)
                    oofe.drain()
                    // Deliver any pending global-snapshot writes (e.g. from native events or drained
                    // tasks above) into the Recomposer BEFORE clearing dirtyCompose and running
                    // performFrame(now), so they are consumed in THIS frame rather than triggering a
                    // stale duplicate invalidation in the trailing drainDueTasks() pass.
                    Snapshot.sendApplyNotifications()
                    dirtyCompose.set(false)
                    inPrepareLayout = true
                    try {
                        recomposer.performFrame(now)
                    } finally {
                        inPrepareLayout = false
                    }
                    uiDispatcher.drainDueTasks(safeHandleException)
                    inPrepareDraw = true
                    try {
                        composeScene.measureAndLayout()
                    } finally {
                        inPrepareDraw = false
                    }
                } catch (t: Throwable) {
                    safeHandleException(t)
                }
                // The tasks and layout above may have ended the window (a failed window request).
                if (!nativeWork.isLive) return

                val bbIdx = loadedNative.getCurrentBackbufferIndex(wh)
                val prepRes = loadedNative.prepareBackbuffer(wh, bbIdx)
                if (prepRes == DcompAbi.ERR_DEVICE_LOST) {
                    handleDeviceLost()
                    return
                }
                check(prepRes == DcompAbi.OK) { "dcomp_window_prepare_backbuffer failed: ${DcompAbi.resultName(prepRes)}" }

                val surface = host.surfaceForBackbuffer(bbIdx)
                val skiaCanvas = surface.canvas
                val saveCount = skiaCanvas.save()
                try {
                    // Clear to fully transparent premultiplied black so underlay planes shine through alpha areas
                    skiaCanvas.clear(0x00000000)
                    composeScene.draw(skiaCanvas.asComposeCanvas())
                } catch (t: Throwable) {
                    safeHandleException(t)
                } finally {
                    skiaCanvas.restoreToCount(saveCount)
                }

                // Consume dirtyVisuals BEFORE presentAndCommit so a requestCommit() arriving during
                // or immediately after the native commit is preserved for the next pass.
                if (!nativeWork.isLive) return
                dirtyVisuals.set(false)
                surface.flushAndSubmit(syncCpu = false)
                val presentRes = loadedNative.presentAndCommit(wh, syncInterval, 0)
                if (presentRes == DcompAbi.ERR_DEVICE_LOST) {
                    handleDeviceLost()
                    return
                }
                check(presentRes == DcompAbi.OK) { "dcomp_window_present_and_commit failed: ${DcompAbi.resultName(presentRes)}" }

                consecutiveDeviceLost = 0
                if (composeScene.hasPendingMeasureOrLayout || composeScene.hasPendingDraw) {
                    dirtyCompose.set(true)
                }
                notifyFramePresented(System.nanoTime())
            } catch (t: Throwable) {
                // Latched before the finally below flushes queued window requests into a failed window.
                if (loopStarted) termination.fail(t)
                throw t
            } finally {
                inRenderFrame = false
                flushSafeDeferredWork()
            }
        }

        fun applySyncResize(initialW: Int, initialH: Int, initialDpi: Float) {
            if (!running.get() || !nativeWork.isLive || initialW <= 0 || initialH <= 0) return
            // Never close/reallocate Skia surfaces mid-draw or re-enter FlushCoroutineDispatcher.flush()
            // during a synchronous ComposeScene input/IME dispatch; latch and apply immediately after.
            if (inRenderFrame || inSyncResize || sceneDispatchDepth > 0) {
                pendingResize = Triple(initialW, initialH, initialDpi)
                return
            }
            inSyncResize = true
            try {
                var target: Triple<Int, Int, Float>? = Triple(initialW, initialH, initialDpi)
                while (target != null && running.get() && nativeWork.isLive) {
                    val (newW, newH, newDpi) = target
                    pendingResize = null

                    val scale = if (newDpi > 0f) newDpi else 1f
                    val scaleChanged = kotlin.math.abs(currentDpiScale - scale) > 0.001f
                    currentDpiScale = scale
                    val sizeChanged = (host.widthPx != newW || host.heightPx != newH)

                    state.updateNativeMetrics(newW, newH, scale)
                    windowInfo.containerSize = IntSize(newW, newH)
                    windowInfo.containerDpSize = DpSize((newW / scale).dp, (newH / scale).dp)
                    composeScene.density = Density(scale)
                    composeScene.size = IntSize(newW, newH)
                    if (scaleChanged) {
                        refreshOsInputSettings()
                    }

                    if (sizeChanged) {
                        val resizeRes = host.resize(newW, newH)
                        if (resizeRes == DcompAbi.ERR_DEVICE_LOST) {
                            handleDeviceLost()
                        } else if (resizeRes != DcompAbi.OK) {
                            recoverGraphics(currentPreferWarp)
                        }
                        syncResizeCount++
                        state.updateSyncResizeCount(syncResizeCount)
                        frameSlotAcquired = false
                        frameWaitStartNanos = 0L
                        // Never present while hidden or before Wayland xdg_surface.configure completes,
                        // otherwise a hidden resize callback would attach a buffer and remap the window.
                        if (isVisible.get() && (!isWaylandBackend || loadedNative.isConfigured(wh))) {
                            renderComposeFrame(syncInterval = 0)
                        } else {
                            dirtyCompose.set(true)
                        }
                    } else if (scaleChanged) {
                        dirtyCompose.set(true)
                    }
                    target = pendingResize
                }
            } catch (t: Throwable) {
                if (loopStarted) termination.fail(t) else safeHandleException(t)
            } finally {
                inSyncResize = false
                flushSafeDeferredWork()
            }
        }

        flushSafeDeferredWork = {
            if (!inFlushSafeWork && !inRenderFrame && !inSyncResize && sceneDispatchDepth == 0) {
                if (shouldClose.get() || !nativeWork.isLive) {
                    pendingResize = null
                    mutationQueue.clear()
                } else {
                    inFlushSafeWork = true
                    try {
                        while (!shouldClose.get() && nativeWork.isLive && !inRenderFrame && !inSyncResize && sceneDispatchDepth == 0) {
                            val resize = pendingResize
                            if (resize != null) {
                                pendingResize = null
                                applySyncResize(resize.first, resize.second, resize.third)
                                continue
                            }
                            if (!mutationQueue.flushIfSafe()) break
                        }
                        if (shouldClose.get() || !nativeWork.isLive) {
                            pendingResize = null
                            mutationQueue.clear()
                        }
                    } finally {
                        inFlushSafeWork = false
                    }
                }
            }
        }

        fun requestClose(reason: DirectCompositionCloseReason) {
            closeReason = reason
            try {
                onCloseRequest(reason)
            } catch (t: Throwable) {
                safeHandleException(t)
            }
        }

        // Windows' WM_ENDSESSION(TRUE): the process may be ended once this callback returns. As AWT does, the JVM is
        // ended as for SIGTERM (its shutdown hooks, or the app's TERM handler) while this thread keeps the window's
        // messages and the UI thread's tasks going; the callback doesn't return, the JVM's end halts the process.
        fun endSession() {
            if (sessionEnding) return
            sessionEnding = true
            try {
                Signal.raise(Signal("TERM"))
            } catch (_: IllegalArgumentException) {
                return // no TERM on this runtime: the session's end is the system's
            }
            try {
                while (true) {
                    loadedNative.pollEvents(wh, quitOut)
                    uiDispatcher.drainDueTasks(safeHandleException)
                    oofe.drain()
                    // After the tasks, before the check: a later post sends a new wake message (the window's wake
                    // works until teardown, whether or not the window failed).
                    uiDispatcher.clearWakeFlag()
                    val waitNanos = uiDispatcher.nextWaitNanos()
                    if (waitNanos == 0L) continue
                    // -1: INFINITE, until a message (the dispatcher's wake posts one) or the next task's due time.
                    val waitMs = if (waitNanos < 0L) -1 else ((waitNanos + 999_999L) / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong() - 1).toInt()
                    loadedNative.waitEvents(wh, waitMs, waitForFrameLatency = false, frameReadyOut)
                }
            } catch (t: Throwable) {
                // The window's messages broke: the UI thread's tasks run on without them until the JVM halts.
                safeHandleException(t)
                pumpUiThreadUntil(uiDispatcher, oofe, isDone = { false }, onException = safeHandleException)
            }
        }

        fun commitBareVisuals() {
            if (!nativeWork.isLive) return
            val res = loadedNative.commitVisuals(wh)
            when (res) {
                DcompAbi.OK -> notifyBareParentCommit(System.nanoTime())
                DcompAbi.ERR_DEVICE_LOST -> handleDeviceLost()
                else -> error("dcomp_window_commit_visuals failed: ${DcompAbi.resultName(res)}")
            }
        }

        fun handleNativeEvent(ev: NativeEventData) {
            // A lost or failed window takes no more input, resizes or close requests (including the rest of a batch
            // the failure happened in); only the session's end still matters.
            if (!nativeWork.isLive && ev.type != DcompAbi.EVENT_SESSION_ENDING) return
            val dispatchesScene = ev.type != DcompAbi.EVENT_WAKE &&
                ev.type != DcompAbi.EVENT_SESSION_ENDING &&
                ev.type != DcompAbi.EVENT_RESIZED &&
                ev.type != DcompAbi.EVENT_DPI_CHANGED
            if (dispatchesScene) sceneDispatchDepth++
            try {
                when (ev.type) {
                    DcompAbi.EVENT_CLOSE_REQUESTED -> {
                        // Once the app closed the window, later requests (already queued) are moot; after a veto
                        // (no close) each new request is delivered.
                        if (!shouldClose.get()) requestClose(DirectCompositionCloseReason.User)
                    }
                    DcompAbi.EVENT_SESSION_ENDING -> {
                        endSession()
                    }
                    DcompAbi.EVENT_FOCUS_CHANGED -> {
                        val focused = ev.i0 != 0
                        windowInfo.isWindowFocused = focused
                        state.updateFocus(focused)
                        windowInfo.keyboardModifiers = Win32InputTranslator.toModifiers(ev.modifiers)
                        if (focused && isWaylandBackend && state.placementMode == WindowPlacementMode.Minimized) {
                            state.updatePlacementModeFromNative(state.confirmedPlacementMode)
                            frameSlotAcquired = false
                            frameWaitStartNanos = 0L
                            dirtyCompose.set(true)
                        }
                        if (!focused) {
                            scenePointers.cancel(composeScene)
                        }
                    }
                    DcompAbi.EVENT_STATE_CHANGED -> {
                        val mode = when (ev.i0) {
                            DcompAbi.PLACEMENT_MINIMIZED -> WindowPlacementMode.Minimized
                            DcompAbi.PLACEMENT_MAXIMIZED -> WindowPlacementMode.Maximized
                            DcompAbi.PLACEMENT_FULLSCREEN -> WindowPlacementMode.Fullscreen
                            else -> WindowPlacementMode.Normal
                        }
                        val wasRequestedMinimized = state.placementMode == WindowPlacementMode.Minimized
                        // On Wayland, xdg_toplevel.set_minimized is advisory/unconfirmed; never gate drawing on it.
                        val wasMinimized = isMinimized.getAndSet(!isWaylandBackend && mode == WindowPlacementMode.Minimized)
                        state.updatePlacementModeFromNative(mode)
                        if (mode != WindowPlacementMode.Minimized && (wasMinimized || wasRequestedMinimized || isWaylandBackend)) {
                            frameSlotAcquired = false
                            frameWaitStartNanos = 0L
                            dirtyCompose.set(true)
                        }
                    }
                    DcompAbi.EVENT_THEME_CHANGED -> {
                        state.updateSystemTheme(toSystemTheme(ev.i0))
                        state.updateShellTheme(toSystemTheme(ev.i1))
                        refreshOsInputSettings()
                        dirtyCompose.set(true)
                    }
                    DcompAbi.EVENT_DECORATION_CHANGED -> {
                        state.updateUsesClientSideDecorations(ev.i0 == DcompAbi.DECORATION_CLIENT_SIDE)
                        dirtyCompose.set(true)
                    }
                    DcompAbi.EVENT_DPI_CHANGED -> {
                        val scale = if (ev.f0 > 0f) ev.f0 else 1f
                        currentDpiScale = scale
                        composeScene.density = Density(scale)
                        windowInfo.containerDpSize = DpSize((host.widthPx / scale).dp, (host.heightPx / scale).dp)
                        state.updateNativeMetrics(host.widthPx, host.heightPx, scale)
                        refreshOsInputSettings()
                        dirtyCompose.set(true)
                    }
                    DcompAbi.EVENT_RESIZED -> {
                        applySyncResize(ev.i0, ev.i1, ev.f0)
                    }
                    DcompAbi.EVENT_MOUSE_MOVE -> {
                        val pos = Offset(ev.f0, ev.f1)
                        lastMousePos = pos
                        val mods = Win32InputTranslator.toModifiers(ev.modifiers)
                        val btns = Win32InputTranslator.toPointerButtons(ev.buttonsMask)
                        windowInfo.keyboardModifiers = mods
                        if (!mouseEntered) {
                            mouseEntered = true
                            scenePointers.sendMouse(composeScene, PointerEventType.Enter, pos, btns, mods, ev.timestampMs)
                        }
                        scenePointers.sendMouse(composeScene, PointerEventType.Move, pos, btns, mods, ev.timestampMs)
                    }
                    DcompAbi.EVENT_MOUSE_LEAVE -> {
                        mouseEntered = false
                        val mods = Win32InputTranslator.toModifiers(ev.modifiers)
                        scenePointers.sendMouse(
                            composeScene, PointerEventType.Exit, lastMousePos, PointerButtons(), mods, ev.timestampMs,
                        )
                    }
                    DcompAbi.EVENT_MOUSE_BUTTON -> {
                        val pos = Offset(ev.f0, ev.f1)
                        lastMousePos = pos
                        val down = ev.i1 != 0
                        val btn = Win32InputTranslator.toPointerButton(ev.i0)
                        val mods = Win32InputTranslator.toModifiers(ev.modifiers)
                        val btns = Win32InputTranslator.toPointerButtons(ev.buttonsMask)
                        windowInfo.keyboardModifiers = mods
                        val accepted = scenePointers.sendMouse(
                            composeScene,
                            eventType = if (down) PointerEventType.Press else PointerEventType.Release,
                            position = pos,
                            buttons = btns,
                            keyboardModifiers = mods,
                            timeMillis = ev.timestampMs,
                            button = btn,
                        )
                        // Only a press the scene got may start a window move/resize/menu (Wayland input serial).
                        // The app's input handlers may have ended the window.
                        if (down && accepted && nativeWork.isLive) loadedNative.setActiveGesture(wh, isTouch = false, id = ev.i0)
                    }
                    DcompAbi.EVENT_MOUSE_WHEEL -> {
                        val pos = Offset(ev.f0, ev.f1)
                        lastMousePos = pos
                        Win32RuntimeHooks.lastWheelScrollLines = ev.i1
                        val mods = Win32InputTranslator.toModifiers(ev.modifiers)
                        val btns = Win32InputTranslator.toPointerButtons(ev.buttonsMask)
                        // Shift + vertical wheel maps to horizontal scroll (matching Windows UX)
                        val scrollDelta = if (mods.isShiftPressed && ev.f2 == 0f && ev.f3 != 0f) {
                            Offset(ev.f3, 0f)
                        } else {
                            Offset(ev.f2, ev.f3)
                        }
                        windowInfo.keyboardModifiers = mods
                        scenePointers.sendMouse(
                            composeScene,
                            eventType = PointerEventType.Scroll,
                            position = pos,
                            buttons = btns,
                            keyboardModifiers = mods,
                            timeMillis = ev.timestampMs,
                            scrollDelta = scrollDelta,
                        )
                    }
                    DcompAbi.EVENT_KEY -> {
                        platformContext.inputModeManager.requestInputMode(InputMode.Keyboard)
                        val down = ev.i3 != 0
                        val key = Win32InputTranslator.toComposeKey(ev.i0, ev.i2)
                        val mods = Win32InputTranslator.toModifiers(ev.modifiers)
                        val typedCp = if (down) (ev.reserved and 0xFFFFFFFFL).toInt() else 0
                        windowInfo.keyboardModifiers = mods
                        val keyEvent = KeyEvent(
                            key = key,
                            type = if (down) KeyEventType.KeyDown else KeyEventType.KeyUp,
                            codePoint = typedCp,
                            isCtrlPressed = mods.isCtrlPressed,
                            isMetaPressed = mods.isMetaPressed,
                            isAltPressed = mods.isAltPressed,
                            isShiftPressed = mods.isShiftPressed,
                        )
                        platformContext.sendKeyEvent(composeScene, keyEvent)
                    }
                    DcompAbi.EVENT_CHAR -> {
                        val cp = ev.i2
                        if (cp > 0) {
                            val mods = Win32InputTranslator.toModifiers(ev.modifiers)
                            val keyEvent = KeyEvent(
                                key = Key.Unknown,
                                type = KeyEventType.Unknown,
                                codePoint = cp,
                                isCtrlPressed = mods.isCtrlPressed,
                                isMetaPressed = mods.isMetaPressed,
                                isAltPressed = mods.isAltPressed,
                                isShiftPressed = mods.isShiftPressed,
                            )
                            composeScene.sendKeyEvent(keyEvent)
                        }
                    }
                    DcompAbi.EVENT_POINTER_TOUCH -> {
                        platformContext.inputModeManager.requestInputMode(InputMode.Touch)
                        val mods = Win32InputTranslator.toModifiers(ev.modifiers)
                        windowInfo.keyboardModifiers = mods
                        // ev.i1 phase: 1=down, 2=move, 3=up, 4=cancel
                        val accepted = scenePointers.sendTouch(
                            composeScene, ev.i0, ev.i1, Offset(ev.f0, ev.f1), ev.f2, mods, ev.timestampMs,
                        )
                        if (ev.i1 == 1 && accepted && nativeWork.isLive) loadedNative.setActiveGesture(wh, isTouch = true, id = ev.i0)
                    }
                    DcompAbi.EVENT_POINTER_CANCEL -> {
                        // One contact or all: cancelling is scene-wide, so every pointer is forgotten with it.
                        scenePointers.cancel(composeScene)
                    }
                    DcompAbi.EVENT_ENTER_SIZE_MOVE -> {
                        inModalSizeMove = true
                    }
                    DcompAbi.EVENT_EXIT_SIZE_MOVE -> {
                        inModalSizeMove = false
                        frameWaitStartNanos = 0L
                    }
                    DcompAbi.EVENT_WAKE -> {
                        uiDispatcher.clearWakeFlag()
                        val canModalPresent = inModalSizeMove && !inRenderFrame && !inSyncResize &&
                            !isMinimized.get() && isVisible.get() && (!isWaylandBackend || loadedNative.isConfigured(wh))
                        if (canModalPresent) {
                            uiDispatcher.drainDueTasks(safeHandleException)
                            oofe.drain()
                            val needsModalFrame = dirtyCompose.get() ||
                                composeScene.hasPendingMeasureOrLayout ||
                                composeScene.hasPendingDraw
                            try {
                                if (needsModalFrame) {
                                    renderComposeFrame(syncInterval = 0)
                                } else if (dirtyVisuals.getAndSet(false)) {
                                    commitBareVisuals()
                                }
                            } catch (t: Throwable) {
                                termination.fail(t)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                safeHandleException(t)
            } finally {
                if (dispatchesScene) {
                    sceneDispatchDepth--
                    if (sceneDispatchDepth == 0) {
                        flushSafeDeferredWork()
                    }
                }
            }
        }

        // Bind state mutators through one strictly ordered UI-local mutation queue flushed at the
        // outermost safe dispatch/frame exit (before the next input event in a dispatch batch) and
        // dropped immediately once close is requested.
        fun runWindowMutationSafe(deferIfInFrame: Boolean = false, action: () -> Unit) {
            mutationQueue.submit(deferIfUnsafe = deferIfInFrame, action = action)
        }

        state.onTitleChanged = { title -> runWindowMutationSafe { loadedNative.setTitle(wh, title) } }
        state.onPlacementModeChanged = { mode ->
            runWindowMutationSafe(deferIfInFrame = true) {
                val m = when (mode) {
                    WindowPlacementMode.Normal -> DcompAbi.PLACEMENT_NORMAL
                    WindowPlacementMode.Minimized -> DcompAbi.PLACEMENT_MINIMIZED
                    WindowPlacementMode.Maximized -> DcompAbi.PLACEMENT_MAXIMIZED
                    WindowPlacementMode.Fullscreen -> DcompAbi.PLACEMENT_FULLSCREEN
                }
                loadedNative.setPlacementMode(wh, m)
            }
        }
        state.onAlwaysOnTopChanged = { enabled -> runWindowMutationSafe { loadedNative.setAlwaysOnTop(wh, enabled) } }
        state.onDarkTitleBarChanged = { enabled -> runWindowMutationSafe { loadedNative.setDarkTitlebar(wh, enabled) } }
        state.onMinMaxSizeChanged = { minW, minH, maxW, maxH ->
            runWindowMutationSafe(deferIfInFrame = true) { loadedNative.setMinMaxSize(wh, minW, minH, maxW, maxH) }
        }
        state.onSetIconBgra = { pixels, w, h, size ->
            runWindowMutationSafe {
                val nativeSize = when (size) {
                    WindowIconSize.Both -> DcompAbi.ICON_SIZE_BOTH
                    WindowIconSize.Small -> DcompAbi.ICON_SIZE_SMALL
                    WindowIconSize.Big -> DcompAbi.ICON_SIZE_BIG
                }
                val res = loadedNative.setIconBgra(wh, nativeSize, pixels, w, h)
                check(res == DcompAbi.OK) { "dcomp_window_set_icon_bgra_sized failed: ${DcompAbi.resultName(res)}" }
            }
        }
        var lastPlacement: WindowPlacementSnapshot? = null
        state.onCapturePlacement = {
            assertOnUiThread("capturePlacement")
            // Once the window is lost, the placement it last had (else the state's own fallback).
            if (!nativeWork.isLive) {
                lastPlacement
            } else {
                val p = loadedNative.getPlacement(wh)
                val m = when (p.mode) {
                    DcompAbi.PLACEMENT_MINIMIZED -> WindowPlacementMode.Minimized
                    DcompAbi.PLACEMENT_MAXIMIZED -> WindowPlacementMode.Maximized
                    DcompAbi.PLACEMENT_FULLSCREEN -> WindowPlacementMode.Fullscreen
                    else -> WindowPlacementMode.Normal
                }
                WindowPlacementSnapshot(p.x, p.y, p.width, p.height, m).also { lastPlacement = it }
            }
        }
        state.onRestorePlacement = { snap ->
            runWindowMutationSafe(deferIfInFrame = true) {
                val m = when (snap.mode) {
                    WindowPlacementMode.Normal -> DcompAbi.PLACEMENT_NORMAL
                    WindowPlacementMode.Minimized -> DcompAbi.PLACEMENT_MINIMIZED
                    WindowPlacementMode.Maximized -> DcompAbi.PLACEMENT_MAXIMIZED
                    WindowPlacementMode.Fullscreen -> DcompAbi.PLACEMENT_FULLSCREEN
                }
                val res = loadedNative.setPlacement(wh, NativePlacement(snap.x, snap.y, snap.width, snap.height, m))
                check(res == DcompAbi.OK) { "dcomp_window_set_placement failed: ${DcompAbi.resultName(res)}" }
            }
        }
        state.onSetBoundsPx = { x, y, w, h ->
            runWindowMutationSafe(deferIfInFrame = true) {
                val res = loadedNative.setBoundsPx(wh, x, y, w, h)
                check(res == DcompAbi.OK) { "dcomp_window_set_bounds_px failed: ${DcompAbi.resultName(res)}" }
            }
        }
        fun failWindow(throwable: Throwable) {
            if (loopStarted) {
                // A failure while running is the app's to end (a Failure close request), not an exception out of run.
                termination.fail(throwable)
                return
            }
            fatalError.compareAndSet(null, throwable)
            shouldClose.set(true)
            pendingResize = null
            mutationQueue.clear()
            safeWakeWindow()
        }

        fun applyVisibleState(wantVisible: Boolean, expectedGeneration: Long) {
            if (!visibilityCoordinator.isCurrent(wantVisible, expectedGeneration)) return
            try {
                if (!wantVisible) {
                    isVisible.set(false)
                    isMinimized.set(false)
                    state.updateVisibleFromHost(false)
                    loadedNative.showWindow(wh, false)
                    return
                }
                if (isVisible.get()) {
                    state.updateVisibleFromHost(true)
                    return
                }
                if (isWaylandBackend) {
                    isVisible.set(true)
                    state.updateVisibleFromHost(true)
                    loadedNative.showWindow(wh, true)
                    when (state.placementMode) {
                        WindowPlacementMode.Maximized -> loadedNative.setPlacementMode(wh, DcompAbi.PLACEMENT_MAXIMIZED)
                        WindowPlacementMode.Fullscreen -> loadedNative.setPlacementMode(wh, DcompAbi.PLACEMENT_FULLSCREEN)
                        WindowPlacementMode.Minimized, WindowPlacementMode.Normal -> {}
                    }
                    frameSlotAcquired = false
                    frameWaitStartNanos = 0L
                    dirtyCompose.set(true)
                    // Always map the first buffer BEFORE requesting Wayland minimization so the compositor
                    // registers and can reactivate the toplevel. On remap after hide, wait asynchronously
                    // in the main loop until xdg_surface.configure arrives; setPlacementMode(Minimized)
                    // latches pending_minimize_after_map in native when unmapped.
                    if (loadedNative.isConfigured(wh)) {
                        renderComposeFrame(syncInterval = 0)
                    }
                    // Recheck after Frame 0 callbacks (which may have requested hide or close).
                    // Any non-closing hide was atomically enqueued behind this show and runs next
                    // in the same drain loop to unmap cleanly.
                    if (!visibilityCoordinator.isCurrent(wantVisible = true, expectedGeneration = expectedGeneration)) {
                        return
                    }
                    if (state.placementMode == WindowPlacementMode.Minimized) {
                        loadedNative.setPlacementMode(wh, DcompAbi.PLACEMENT_MINIMIZED)
                    }
                } else {
                    // Establish final hidden geometry (including fullscreen and maximized client size)
                    // BEFORE rendering Frame 0 so the first visible frame never flashes at normal size.
                    loadedNative.setPlacementMode(wh, placementModeToNative(state.placementMode))
                    if (composePresentCount == 0L || dirtyCompose.get()) {
                        renderComposeFrame(syncInterval = 0)
                    }
                    // Recheck close and latest requested visibility before actually showing the HWND
                    if (!visibilityCoordinator.isCurrent(wantVisible = true, expectedGeneration = expectedGeneration)) {
                        return
                    }
                    isVisible.set(true)
                    state.updateVisibleFromHost(true)
                    loadedNative.showWindow(wh, true)
                }
            } catch (t: Throwable) {
                failWindow(t)
                throw t
            }
        }

        state.onVisibleChanged = { wantVisible ->
            visibilityCoordinator.requestVisible(wantVisible, ::applyVisibleState)
        }
        state.onBringToFront = { token ->
            visibilityCoordinator.requestBringToFront(token) { tok, expectedGen ->
                if (!visibilityCoordinator.isCurrent(wantVisible = true, expectedGeneration = expectedGen)) {
                    return@requestBringToFront
                }
                if (!isVisible.get()) {
                    applyVisibleState(true, expectedGen)
                } else {
                    state.updateVisibleFromHost(true)
                }
                if (!visibilityCoordinator.isCurrent(wantVisible = true, expectedGeneration = expectedGen)) {
                    return@requestBringToFront
                }
                loadedNative.bringToFront(wh, tok)
            }
        }

        state.onRequestClose = {
            shouldClose.set(true)
            pendingResize = null
            mutationQueue.clear()
            safeWakeWindow()
            LockSupport.unpark(uiThread)
        }

        val scope = object : DirectCompositionWindowScope {
            override val windowState: DirectCompositionWindowState = state

            override fun createPlane(layer: CompositionPlaneLayer, zOrder: Int): CompositionPlane {
                assertOnUiThread("createPlane")
                check(nativeWork.isLive) { "Window is closed" }
                val nativeLayer = if (layer == CompositionPlaneLayer.Overlay) DcompAbi.PLANE_OVERLAY else DcompAbi.PLANE_UNDERLAY
                val planeHandle = loadedNative.createPlane(wh, nativeLayer, zOrder)
                val plane = NativeCompositionPlane(
                    native = loadedNative,
                    handle = planeHandle,
                    layer = layer,
                    isLive = { nativeWork.isLive },
                    ui = uiDispatcher,
                    assertUiThread = { assertOnUiThread("CompositionPlane") },
                    onVisualDirty = { dirtyVisuals.set(true) },
                    onClosed = { trackedPlanes.remove(it) },
                )
                trackedPlanes.add(plane)
                dirtyVisuals.set(true)
                return plane
            }

            override fun createSyntheticUnderlay(widthPx: Int, heightPx: Int): SyntheticUnderlaySurface {
                assertOnUiThread("createSyntheticUnderlay")
                check(nativeWork.isLive) { "Window is closed" }
                val synthHandle = loadedNative.synthCreate(wh, widthPx, heightPx)
                val synth = SyntheticUnderlaySurface(loadedNative.syntheticUnderlay(synthHandle), uiDispatcher) { closedSynth ->
                    trackedSynths.remove(closedSynth)
                }
                trackedSynths.add(synth)
                return synth
            }

            override fun recreateGraphics(preferWarp: Boolean) {
                uiDispatcher.callOnUiThread(Unit) { if (nativeWork.isLive) recoverGraphics(preferWarp) }
            }

            override fun addGraphicsLifecycleListener(
                onBeforeRelease: () -> Unit,
                onAfterRecreate: () -> Unit,
            ): AutoCloseable {
                graphicsBeforeReleaseListeners.add(onBeforeRelease)
                graphicsRecreatedListeners.add(onAfterRecreate)
                return AutoCloseable {
                    graphicsBeforeReleaseListeners.remove(onBeforeRelease)
                    graphicsRecreatedListeners.remove(onAfterRecreate)
                }
            }

            override fun addOnGraphicsRecreatedListener(listener: () -> Unit): AutoCloseable {
                graphicsRecreatedListeners.add(listener)
                return AutoCloseable { graphicsRecreatedListeners.remove(listener) }
            }

            override fun getClipboardText(): String? = safeClipboardGet()

            override fun setClipboardText(text: String) {
                safeClipboardSet(text)
            }

            override fun getClientRectScreenPx(): IntArray =
                uiDispatcher.callOnUiThread(null) { if (nativeWork.isLive) loadedNative.getClientRectScreen(wh) else null }
                    ?: error("Window is closed")

            override fun runOnUiThread(block: () -> Unit) {
                runOnUiThreadSafe(block)
            }

            override fun startWindowMove() {
                runWindowMutationSafe(deferIfInFrame = true) {
                    sceneDispatchDepth++
                    try {
                        scenePointers.cancel(composeScene)
                    } finally {
                        sceneDispatchDepth--
                    }
                    if (!shouldClose.get() && nativeWork.isLive) {
                        loadedNative.beginMove(wh)
                    }
                }
            }

            override fun startWindowResize(edge: WindowResizeEdge) {
                val nativeEdge = when (edge) {
                    WindowResizeEdge.Top -> DcompAbi.RESIZE_EDGE_TOP
                    WindowResizeEdge.Bottom -> DcompAbi.RESIZE_EDGE_BOTTOM
                    WindowResizeEdge.Left -> DcompAbi.RESIZE_EDGE_LEFT
                    WindowResizeEdge.Right -> DcompAbi.RESIZE_EDGE_RIGHT
                    WindowResizeEdge.TopLeft -> DcompAbi.RESIZE_EDGE_TOP_LEFT
                    WindowResizeEdge.TopRight -> DcompAbi.RESIZE_EDGE_TOP_RIGHT
                    WindowResizeEdge.BottomLeft -> DcompAbi.RESIZE_EDGE_BOTTOM_LEFT
                    WindowResizeEdge.BottomRight -> DcompAbi.RESIZE_EDGE_BOTTOM_RIGHT
                }
                runWindowMutationSafe(deferIfInFrame = true) {
                    sceneDispatchDepth++
                    try {
                        scenePointers.cancel(composeScene)
                    } finally {
                        sceneDispatchDepth--
                    }
                    if (!shouldClose.get() && nativeWork.isLive) {
                        loadedNative.beginResize(wh, nativeEdge)
                    }
                }
            }

            override fun showWindowMenu(xPx: Int, yPx: Int) {
                runWindowMutationSafe(deferIfInFrame = true) {
                    sceneDispatchDepth++
                    try {
                        scenePointers.cancel(composeScene)
                    } finally {
                        sceneDispatchDepth--
                    }
                    if (!shouldClose.get() && nativeWork.isLive) {
                        loadedNative.showWindowMenu(wh, xPx, yPx)
                    }
                }
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                assertOnUiThread("sendKeyEvent")
                if (!nativeWork.isLive) return false
                platformContext.inputModeManager.requestInputMode(InputMode.Keyboard)
                sceneDispatchDepth++
                val consumed = try {
                    platformContext.sendKeyEvent(composeScene, event)
                } finally {
                    sceneDispatchDepth--
                    if (sceneDispatchDepth == 0) {
                        flushSafeDeferredWork()
                    }
                }
                dirtyCompose.set(true)
                safeWakeWindow()
                return consumed
            }

            override fun requestCommit() {
                dirtyVisuals.set(true)
                safeWakeWindow()
            }

            override fun addOnFramePresentedListener(listener: (FrameTelemetry) -> Unit): AutoCloseable {
                framePresentedListeners.add(listener)
                return AutoCloseable { framePresentedListeners.remove(listener) }
            }

            @UnsafeNativeHandleApi
            override val hwnd: Long
                get() = if (nativeWork.isLive) windowHwnd else 0L

            @UnsafeNativeHandleApi
            override val nativeDisplayHandle: Long
                get() = if (nativeWork.isLive) host.nativeDisplayPtr else 0L

            @UnsafeNativeHandleApi
            override val nativeSurfaceHandle: Long
                get() = if (!nativeWork.isLive) 0L else host.nativeSurfacePtr.takeIf { it != 0L } ?: windowHwnd

            @UnsafeNativeHandleApi
            override val d3d12DeviceHandle: Long
                get() = if (nativeWork.isLive) host.d3d12DevicePtr else 0L

            @UnsafeNativeHandleApi
            override val d3d12CommandQueueHandle: Long
                get() = if (nativeWork.isLive) host.d3d12CommandQueuePtr else 0L
        }

        loadedNative.setCallbacks(
            cbArena,
            wh,
            onEvent = { ev ->
                nativeCallbackDepth++
                try {
                    handleNativeEvent(ev)
                } finally {
                    nativeCallbackDepth--
                }
            },
            onSyncResize = { w, h, dpi ->
                nativeCallbackDepth++
                try {
                    applySyncResize(w, h, dpi)
                } finally {
                    nativeCallbackDepth--
                }
            },
        )
        loadedNative.setImeCallback(cbArena, wh) { update ->
            // As native events: none once the window is lost or failed (including later in a failed batch).
            if (!nativeWork.isLive) return@setImeCallback
            nativeCallbackDepth++
            sceneDispatchDepth++
            try {
                imeController.onNativeImeUpdate(update)
            } catch (t: Throwable) {
                safeHandleException(t)
            } finally {
                sceneDispatchDepth--
                if (sceneDispatchDepth == 0) {
                    flushSafeDeferredWork()
                }
                nativeCallbackDepth--
            }
        }

        composeScene.setContent {
            @Suppress("DEPRECATION")
            CompositionLocalProvider(LocalSystemTheme provides toComposeSystemTheme(state.systemTheme)) {
                ClientSideWindowFrame(
                    scope = scope,
                    resizable = config.resizable,
                    showChrome = config.decorated && config.autoClientSideDecorations && state.usesClientSideDecorations,
                    onCloseRequest = { requestClose(DirectCompositionCloseReason.User) },
                ) {
                    content(scope)
                }
            }
        }

        if (config.visibleOnStart) {
            visibilityCoordinator.requestVisible(true, ::applyVisibleState)
        }
        fatalError.get()?.let { throw it }
        if (!shouldClose.get()) {
            onReady?.invoke(scope)
        }
        fatalError.get()?.let { throw it }

        // Main native frame loop (Win32 + DirectComposition / Linux Wayland + EGL)
        var drainedBeforeFrame = false
        loopStarted = true
        var lost = false
        try {
        while (running.get() && !shouldClose.get() && !termination.hasFailed) {
            val quit = loadedNative.pollEvents(wh, quitOut)
            if (quit || shouldClose.get() || termination.hasFailed) break

            // Apply any deferred resize or queued window mutations before draining general UI tasks
            flushSafeDeferredWork()

            uiDispatcher.drainDueTasks(safeHandleException)
            oofe.drain()
            flushSafeDeferredWork()
            if (shouldClose.get() || termination.hasFailed) break

            val needsComposeFrame = dirtyCompose.get() ||
                composeScene.hasPendingMeasureOrLayout ||
                composeScene.hasPendingDraw

            val canPresentNow = (isWaylandBackend || !isMinimized.get()) &&
                isVisible.get() &&
                (!isWaylandBackend || loadedNative.isConfigured(wh))

            if (needsComposeFrame && canPresentNow) {
                if (config.vsync && !frameSlotAcquired) {
                    if (!drainedBeforeFrame && uiDispatcher.hasReadyWork()) {
                        drainedBeforeFrame = true
                        continue
                    }
                    if (frameWaitStartNanos == 0L) {
                        frameWaitStartNanos = System.nanoTime()
                    }
                    val waitMs = uiDispatcher.nextTimeoutMillis(maxWaitMs = 16L).coerceAtLeast(1)
                    val waitState = loadedNative.waitEvents(wh, waitMs, waitForFrameLatency = true, frameReadyOut)
                    if (waitState > 0) {
                        frameSlotAcquired = true
                        frameWaitStartNanos = 0L
                    } else {
                        // Input/wake events (0) or short timer timeouts (-1) must not break VSync cadence;
                        // only fall back if wall-clock wait exceeds 60ms (RDP, headless, occluded, DPMS-off).
                        val elapsedNanos = System.nanoTime() - frameWaitStartNanos
                        if (elapsedNanos < 60_000_000L) {
                            continue
                        }
                        frameWaitStartNanos = 0L
                    }
                }
                val syncInterval = if (config.vsync) 1 else 0
                renderComposeFrame(syncInterval = syncInterval)
                frameSlotAcquired = false
                frameWaitStartNanos = 0L
                drainedBeforeFrame = false
            } else if (canPresentNow && dirtyVisuals.getAndSet(false)) {
                drainedBeforeFrame = false
                frameWaitStartNanos = 0L
                commitBareVisuals()
            } else {
                drainedBeforeFrame = false
                frameWaitStartNanos = 0L
                // Double-check readiness after clearing wake flag so no background wakeup can be lost before sleeping
                uiDispatcher.clearWakeFlag()
                if (shouldClose.get() || termination.hasFailed || uiDispatcher.hasReadyWork() ||
                    mutationQueue.hasPending() || pendingResize != null ||
                    (canPresentNow && (dirtyVisuals.get() || dirtyCompose.get() || composeScene.hasPendingMeasureOrLayout || composeScene.hasPendingDraw))
                ) {
                    continue
                }
                val waitMs = uiDispatcher.nextTimeoutMillis(maxWaitMs = 250L)
                loadedNative.waitEvents(wh, waitMs, waitForFrameLatency = false, frameReadyOut)
            }
        }
        } catch (_: WindowLostException) {
            lost = true
        } catch (e: Exception) {
            termination.fail(e)
        }
        // The window can't be drawn or changed any more (its requests become no-ops; teardown still destroys it):
        // the app hears why, and its UI thread runs on without the window until it closes it.
        termination.end(
            lost = lost,
            cancelInput = {
                pendingResize = null
                mutationQueue.clear()
                scenePointers.cancel(composeScene)
            },
            deliver = ::requestClose,
            isClosed = { shouldClose.get() },
            pump = { pumpUiThreadUntil(uiDispatcher, oofe, isDone = { shouldClose.get() }, onException = safeHandleException) },
        )
        fatalError.get()?.let { throw it }
    } finally {
        running.set(false)
        // No native work for the window from here on, before the app's disposal (which may join its workers) and
        // before any plane is deleted: waiting callers are answered, producers stopped. Only releasing resources.
        nativeWork.stop()
        pendingResize = null
        state.clearNativeHooks()

        val loadedNative = native
        if (loadedNative != null) {
            winHandle?.let { wh ->
                try { loadedNative.clearCallbacks(wh) } catch (_: Throwable) {}
            }
        }

        // Strict teardown order:
        // 0. Destroy the window's architecture owner (as AWT's ComposeContainer.dispose does before the scene goes):
        //    unregister back navigation, and DESTROYED clears its ViewModelStore.
        try { hostPlatformContext?.architectureComponents?.dispose() } catch (_: Throwable) {}
        // 1. Close Compose scene & recomposer FIRST so DisposableEffect.onDispose stops any background underlay threads cleanly.
        try { scene?.close() } catch (_: Throwable) {}
        try { frameRecomposer?.close() } catch (_: Throwable) {}
        try { outOfFrameExecutor?.dispose() } catch (_: Throwable) {}
        try { dispatcher?.shutdown() } catch (_: Throwable) {}

        // 2. Close any remaining caller planes & synthetic underlays before destroying D3D12 device.
        for (p in trackedPlanes.toList()) {
            try { p.close() } catch (_: Throwable) {}
        }
        trackedPlanes.clear()
        for (s in trackedSynths.toList()) {
            try { s.destroyOnUiThread() } catch (_: Throwable) {}
        }
        trackedSynths.clear()

        // 3. Restore runtime shims hooks.
        if (hooksInstalled) {
            Win32RuntimeHooks.detachUiDispatcher(prevUiDispatcher)
            Win32RuntimeHooks.isOnUiThread = prevIsOnUiThread
            Win32RuntimeHooks.clipboardGetText = prevClipGet
            Win32RuntimeHooks.clipboardSetText = prevClipSet
            Win32RuntimeHooks.wheelScrollLinesProvider = prevWheelLines
        }

        // 4. Release Skiko Surfaces + Targets + DirectContext BEFORE native D3D12 device teardown.
        try { skikoHost?.close() } catch (_: Throwable) {}

        // 5. Destroy the window, once no wake from another thread can reach it.
        synchronized(wakeLock) { wakeOpen = false }
        winHandle?.let { wh ->
            if (loadedNative != null) {
                try { loadedNative.destroyWindow(wh) } catch (_: Throwable) {}
            }
            winHandle = null
        }
        try { callbackArena?.close() } catch (_: Throwable) {}
        try { loopArena?.close() } catch (_: Throwable) {}

        // 6. Query debug/leak diagnostics AFTER full D3D12 teardown and ALWAYS shut down COM/global init.
        if (loadedNative != null) {
            dxgiDebugAvailable = try { loadedNative.isDxgiDebugAvailable() } catch (_: Throwable) { false }
            debugErrors = try { loadedNative.getDebugErrorCount() } catch (_: Throwable) { 0 }
            liveObjects = try { loadedNative.reportLiveObjects() } catch (_: Throwable) { 0 }
            if (globalInitDone) {
                try { loadedNative.globalShutdown() } catch (_: Throwable) {}
            }
        }

        activeHostWindowGate.set(false)
    }

    return DirectCompositionRunResult(
        composePresentCount = composePresentCount,
        syncResizeCount = syncResizeCount,
        debugErrorCount = debugErrors,
        liveObjectCount = liveObjects,
        adapterName = adapterName,
        isWarpAdapter = isWarp,
        frameTimestampsNanos = frameTimestamps ?: emptyList(),
        debugLayerActive = debugLayerActive,
        dxgiDebugAvailable = dxgiDebugAvailable,
        closeReason = closeReason,
    )
}
