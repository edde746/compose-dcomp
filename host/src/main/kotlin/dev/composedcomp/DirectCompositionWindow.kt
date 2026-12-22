package dev.composedcomp

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import dev.composedcomp.internal.ComposeStartupPreloader
import dev.composedcomp.internal.DcompAbi
import dev.composedcomp.internal.DcompNative
import dev.composedcomp.internal.WindowSession
import dev.composedcomp.internal.checkShimsActive
import java.util.concurrent.atomic.AtomicBoolean

private val activeHostWindowGate = AtomicBoolean(false)

/** Summary returned when [runDirectCompositionWindow] exits cleanly. */
public data class DirectCompositionRunResult(
    public val telemetry: FrameTelemetry,
    public val adapterName: String,
    public val isWarpAdapter: Boolean,
    /** Present only with [DirectCompositionConfig.enableDebugLayer]. */
    public val diagnostics: DirectCompositionDiagnostics?,
    /**
     * The reason of the last close request delivered to `onCloseRequest` before the window closed; `null` when it
     * closed without one, by the application's own [DirectCompositionWindowState.close].
     */
    public val closeReason: DirectCompositionCloseReason?,
)

/** Graphics validation results, collected after the window was destroyed. */
public data class DirectCompositionDiagnostics(
    public val debugLayerActive: Boolean,
    /** Whether the DXGI debug runtime is installed. Always `false` on Linux. */
    public val dxgiDebugAvailable: Boolean,
    public val debugErrorCount: Int,
    /** Leaked native objects, or `null` on Windows without the DXGI debug runtime, which is needed to count them. */
    public val liveObjectCount: Int?,
)

/**
 * Scope available inside a window's Compose content tree.
 *
 * Unless noted otherwise, call its members on the UI thread; use [runOnUiThread] or `Dispatchers.Main` to get there.
 */
public interface DirectCompositionWindowScope {
    public val windowState: DirectCompositionWindowState

    /**
     * Creates a hardware plane behind ([CompositionPlaneLayer.Underlay]) or above ([CompositionPlaneLayer.Overlay])
     * the Compose surface. Planes of one layer stack by [zOrder].
     */
    public fun createPlane(
        layer: CompositionPlaneLayer = CompositionPlaneLayer.Underlay,
        zOrder: Int = 0,
    ): CompositionPlane

    /**
     * Recreates the graphics device and swapchain, as happens automatically after a device loss. Called from a frame
     * or an input handler, it takes effect right after that returns. Callable from any thread; does nothing once the
     * window has ended.
     */
    public fun recreateGraphics(preferWarp: Boolean = false)

    /**
     * Registers callbacks around graphics recreation (after a device loss or [recreateGraphics]).
     *
     * On Windows, [onBeforeRelease] must release every reference to the old `ID3D12Device`, everything created from
     * it, and every plane's [CompositionPlane.nativeVisualHandle]. While a removed device is still referenced, no new
     * one can be created on that adapter and the window falls back to software rendering. Swapchains attached to planes
     * are dropped: attach new ones in [onAfterRecreate], which runs once the new device is ready.
     *
     * Safe to call from any thread; the callbacks run on the UI thread.
     */
    public fun addGraphicsLifecycleListener(
        onBeforeRelease: () -> Unit = {},
        onAfterRecreate: () -> Unit = {},
    ): AutoCloseable

    /**
     * Reads plain text from the system clipboard, `null` if it has none or the window has ended. Callable from any
     * thread.
     */
    public fun getClipboardText(): String?

    /**
     * Writes plain text to the system clipboard. Returns `false` if the OS refused, for example because another
     * application holds the clipboard, or on Wayland because the window has not received any input yet, and once the
     * window has ended. Callable from any thread.
     */
    public fun setClipboardText(text: String): Boolean

    /**
     * Returns the client area as `[left, top, right, bottom]` in physical pixels: in screen coordinates on Windows,
     * relative to the window itself on Wayland, which does not reveal window positions. Callable from any thread;
     * throws [IllegalStateException] once the window has ended.
     */
    public fun getClientRectScreenPx(): IntArray

    /** Runs [block] on the UI thread: immediately if already on it, otherwise queued. Callable from any thread. */
    public fun runOnUiThread(block: () -> Unit)

    /** Starts an interactive window move. Call it while handling the pointer press or drag that causes it. */
    public fun startWindowMove()

    /** Starts an interactive resize along [edge]. Call it while handling the pointer press or drag that causes it. */
    public fun startWindowResize(edge: WindowResizeEdge)

    /**
     * Opens the OS/compositor window menu at client coordinates ([xPx], [yPx]). On Wayland this works only while
     * handling a pointer press, because the compositor requires that press's serial.
     */
    public fun showWindowMenu(xPx: Int, yPx: Int)

    /**
     * Dispatches a synthetic [KeyEvent] synchronously to the focused element. Returns whether Compose consumed it.
     */
    public fun sendKeyEvent(event: KeyEvent): Boolean

    /**
     * Commits pending plane changes and external Wayland subsurface state without redrawing Compose. Callable from
     * any thread.
     */
    public fun requestCommit()

    /**
     * Registers a listener invoked on the UI thread after every successful parent compositor commit: drawn Compose
     * frames as well as bare [requestCommit] commits. `composePresentCount` tells them apart. Callable from any thread.
     */
    public fun addOnFramePresentedListener(listener: (FrameTelemetry) -> Unit): AutoCloseable

    /** `wl_display*` on Wayland, `0` on Windows. Readable from any thread, like the other handles; `0` after close. */
    @UnsafeNativeHandleApi
    public val nativeDisplayHandle: Long

    /** The window itself: `HWND` on Windows, `wl_surface*` on Wayland. */
    @UnsafeNativeHandleApi
    public val nativeSurfaceHandle: Long

    /**
     * `ID3D12Device*` for external renderers on Windows, `0` on Wayland. It changes when graphics are recreated; see
     * [addGraphicsLifecycleListener] for what must be released then.
     */
    @UnsafeNativeHandleApi
    public val d3d12DeviceHandle: Long

    /** `ID3D12CommandQueue*` on Windows, `0` on Wayland. Changes together with [d3d12DeviceHandle]. */
    @UnsafeNativeHandleApi
    public val d3d12CommandQueueHandle: Long
}

/**
 * Opens a native window hosting Compose Multiplatform and runs it on the calling thread, which becomes the UI thread,
 * until it closes. Everything native has been released when this returns. One window at a time per process.
 *
 * Exceptions thrown by application code go to [exceptionHandler] and the window keeps running, with two exceptions.
 * Whatever fails before [onReady] has returned, including the first frame of a window that starts visible, is thrown
 * from here without calling the handler. An exception that destroys the composition (thrown while composing or in an
 * effect) is a [DirectCompositionCloseReason.Failure], because Compose cannot continue after it.
 *
 * On Windows, when the session ends (logoff, shutdown, restart: `WM_ENDSESSION`), the JVM is ended as for `SIGTERM`
 * (shutdown hooks, or the application's own `TERM` handler) while the UI thread keeps running its tasks, as AWT does.
 * The UI thread then never returns to the window: an application that handles `TERM` itself (`sun.misc.Signal.handle`)
 * must end the JVM from there (`System.exit`, `Runtime.halt`). Closing the window alone leaves the process waiting
 * until Windows ends it.
 *
 * @param onFramePresented called after each Compose frame that was drawn and presented. For bare commits, see
 * [DirectCompositionWindowScope.addOnFramePresentedListener].
 * @param onCloseRequest called on the UI thread when the window should close: the user asked
 * ([DirectCompositionCloseReason.User]), the window was lost ([DirectCompositionCloseReason.WindowLost]) or the host
 * failed while running ([DirectCompositionCloseReason.Failure]). The window and the UI thread stay until the
 * application calls [DirectCompositionWindowState.close].
 * @param onReady called once when the window is up and, if it starts visible, its first frame was requested.
 */
public fun runDirectCompositionWindow(
    state: DirectCompositionWindowState = DirectCompositionWindowState(),
    config: DirectCompositionConfig = DirectCompositionConfig(),
    exceptionHandler: DirectCompositionExceptionHandler = DirectCompositionExceptionHandler.Default,
    onFramePresented: ((FrameTelemetry) -> Unit)? = null,
    onCloseRequest: (DirectCompositionCloseReason) -> Unit = { state.close() },
    onReady: ((DirectCompositionWindowScope) -> Unit)? = null,
    content: @Composable DirectCompositionWindowScope.() -> Unit,
): DirectCompositionRunResult {
    check(activeHostWindowGate.compareAndSet(false, true)) {
        "Another compose-dcomp window is already running in this process; only sequential windows are supported."
    }
    try {
        checkShimsActive()
        val native = DcompNative.load(config.nativeLibraryPath)
        val initFlags = (if (config.enableDebugLayer) DcompAbi.INIT_FLAG_DEBUG_LAYER else 0) or
            (if (config.preferWarp) DcompAbi.INIT_FLAG_PREFER_WARP else 0)
        val initResult = native.globalInit(initFlags)
        check(initResult == DcompAbi.OK) { "dcomp_global_init failed: ${DcompAbi.resultName(initResult)}" }
        try {
            val isWayland = System.getProperty("os.name").startsWith("Linux")
            // The slow parts of startup (GPU device, Skiko, fonts) run in parallel with the Compose setup here.
            if (!isWayland) native.prewarmD3D12Async()
            ComposeStartupPreloader.startAsync()
            if (config.enableDebugLayer) native.resetDebugErrorCount()
            registerSkikoComposeImplementation()

            val session = WindowSession(
                native = native,
                isWayland = isWayland,
                state = state,
                config = config,
                exceptionHandler = exceptionHandler,
                onFramePresented = onFramePresented,
                onCloseRequest = onCloseRequest,
                onReady = onReady,
                content = content,
            )
            session.run()

            val diagnostics = if (config.enableDebugLayer) {
                collectDiagnostics(native, isWayland, session.debugLayerActive)
            } else {
                null
            }
            return DirectCompositionRunResult(
                telemetry = state.telemetry,
                adapterName = state.adapterName,
                isWarpAdapter = state.isWarpAdapter,
                diagnostics = diagnostics,
                closeReason = session.closeReason,
            )
        } finally {
            native.globalShutdown()
        }
    } finally {
        activeHostWindowGate.set(false)
    }
}

private fun collectDiagnostics(
    native: DcompNative,
    isWayland: Boolean,
    debugLayerActive: Boolean,
): DirectCompositionDiagnostics {
    val dxgiDebugAvailable = !isWayland && native.isDxgiDebugAvailable()
    return DirectCompositionDiagnostics(
        debugLayerActive = debugLayerActive,
        dxgiDebugAvailable = dxgiDebugAvailable,
        debugErrorCount = native.getDebugErrorCount(),
        liveObjectCount = if (isWayland || dxgiDebugAvailable) native.reportLiveObjects() else null,
    )
}
