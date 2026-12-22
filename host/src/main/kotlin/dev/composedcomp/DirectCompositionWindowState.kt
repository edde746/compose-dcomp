package dev.composedcomp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntSize

/**
 * OS color-scheme preference reported by the native host (Windows registry / Linux XDG Desktop Portal).
 */
public enum class WindowSystemTheme {
    Unknown,
    Light,
    Dark,
}

public enum class WindowPlacementMode {
    Normal,
    Minimized,
    Maximized,
    Fullscreen,
}

/**
 * Window placement for save/restore across sessions, in physical pixels.
 *
 * The rectangle is always the one the window returns to in [WindowPlacementMode.Normal], even when [mode] is
 * something else. On Windows it is the outer frame; on Wayland it is the client size and [x]/[y] are always 0.
 */
public data class WindowPlacementSnapshot(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val mode: WindowPlacementMode,
)

/**
 * Frame and presentation counters.
 *
 * [composePresentCount] and [lastFrameNanos] advance only when a Compose frame is drawn and presented.
 * [parentCommitCount] and [lastCommitNanos] advance on every successful parent compositor commit, including
 * bare `requestCommit()` commits while the Compose UI is static. [syncResizeCount] counts resizes of the visible
 * window, each of which is drawn before the OS continues.
 */
public data class FrameTelemetry(
    public val composePresentCount: Long = 0L,
    public val syncResizeCount: Long = 0L,
    public val lastFrameNanos: Long = 0L,
    public val parentCommitCount: Long = 0L,
    public val lastCommitNanos: Long = 0L,
)

/**
 * The live window behind a [DirectCompositionWindowState]. Every member may be called from any thread, except
 * [capturePlacement], which reads the native window and belongs to the UI thread.
 */
internal interface WindowBackend {
    fun setTitle(title: String)
    fun setPlacementMode(mode: WindowPlacementMode)
    fun setAlwaysOnTop(enabled: Boolean)
    fun setDarkTitleBar(enabled: Boolean)
    fun setMinMaxSize(limits: WindowSizeLimits)
    fun setIcon(icon: WindowIcon)
    fun setClientBounds(bounds: WindowClientBounds)
    fun restorePlacement(snapshot: WindowPlacementSnapshot)

    /** Current placement, or `null` before the native window exists. */
    fun capturePlacement(): WindowPlacementSnapshot?

    /** [DirectCompositionWindowState.visibility] changed. */
    fun visibilityChanged()
    fun bringToFront(request: ActivationRequest)
    fun close()
}

internal class WindowSizeLimits(val minWidth: Int, val minHeight: Int, val maxWidth: Int, val maxHeight: Int)

internal class WindowIcon(val bgra: ByteArray, val width: Int, val height: Int)

internal class WindowClientBounds(val x: Int, val y: Int, val width: Int, val height: Int)

/** [hideCount] and [visible] change together, so an activation can tell whether a hide came after it. */
internal class VisibilityRequest(val visible: Boolean, val hideCount: Int)

internal class ActivationRequest(val token: String?, val hideCount: Int)

/** One-shot requests made before the window existed. */
internal class PreWindowRequests(val clientBounds: WindowClientBounds?, val activation: ActivationRequest?)

/**
 * Observable state and controls of a window started with [runDirectCompositionWindow].
 *
 * Everything set before the window exists is kept and applied when it is created, before it first becomes
 * visible. After the window closes, the state keeps its values and last placement, so a later window started
 * with the same state continues where the previous one ended.
 */
public class DirectCompositionWindowState(
    initialTitle: String = "Compose DirectComposition",
    initialPlacementMode: WindowPlacementMode = WindowPlacementMode.Normal,
    initialAlwaysOnTop: Boolean = false,
    initialDarkTitleBar: Boolean = true,
    initialVisible: Boolean = true,
) {
    // Guards `backend` together with everything retained while it is null.
    private val lock = Any()
    private var backend: WindowBackend? = null
    private var retainedPlacement: WindowPlacementSnapshot? = null
    private var pendingBounds: WindowClientBounds? = null
    private var pendingActivation: ActivationRequest? = null

    @Volatile
    internal var visibility: VisibilityRequest = VisibilityRequest(initialVisible, hideCount = 0)
        private set

    @Volatile
    internal var sizeLimits: WindowSizeLimits? = null
        private set

    @Volatile
    internal var icon: WindowIcon? = null
        private set

    private var titleState by mutableStateOf(initialTitle)
    private var placementModeState by mutableStateOf(initialPlacementMode)
    private var alwaysOnTopState by mutableStateOf(initialAlwaysOnTop)
    private var darkTitleBarState by mutableStateOf(initialDarkTitleBar)
    private var visibleState by mutableStateOf(initialVisible)

    public var title: String
        get() = titleState
        set(value) {
            if (titleState == value) return
            titleState = value
            liveBackend()?.setTitle(value)
        }

    /**
     * Requested or active window placement mode.
     *
     * Wayland compositors apply changes asynchronously and may refuse them; observe [confirmedPlacementMode]
     * for the mode that is actually in effect.
     */
    public var placementMode: WindowPlacementMode
        get() = placementModeState
        set(value) {
            if (placementModeState == value) return
            placementModeState = value
            liveBackend()?.setPlacementMode(value)
        }

    /**
     * Most recent OS/compositor-confirmed placement mode. Client-side window chrome follows this one, so title bars
     * and borders never shift before the compositor applies the new size.
     */
    public var confirmedPlacementMode: WindowPlacementMode by mutableStateOf(WindowPlacementMode.Normal)
        internal set

    /** Has no effect on Wayland, which offers no protocol for it. */
    public var alwaysOnTop: Boolean
        get() = alwaysOnTopState
        set(value) {
            if (alwaysOnTopState == value) return
            alwaysOnTopState = value
            liveBackend()?.setAlwaysOnTop(value)
        }

    /**
     * Dark title bar, on Windows and in [ClientSideWindowFrame]. Server-side decorations on Wayland follow the
     * compositor's own theme instead.
     */
    public var darkTitleBar: Boolean
        get() = darkTitleBarState
        set(value) {
            if (darkTitleBarState == value) return
            darkTitleBarState = value
            liveBackend()?.setDarkTitleBar(value)
        }

    /** Client area size in physical pixels. */
    public var sizePx: IntSize by mutableStateOf(IntSize.Zero)
        internal set

    public var dpiScale: Float by mutableStateOf(1f)
        internal set

    public var isFocused: Boolean by mutableStateOf(false)
        internal set

    public var adapterName: String by mutableStateOf("")
        internal set

    public var isWarpAdapter: Boolean by mutableStateOf(false)
        internal set

    @Volatile
    public var telemetry: FrameTelemetry = FrameTelemetry()
        internal set

    /**
     * Whether the window should be visible. Set it to hide or show the window; a new window becomes visible only
     * once its first frame is ready.
     */
    public var isVisible: Boolean
        get() = visibleState
        set(value) {
            val live = synchronized(lock) {
                requestVisibility(value)
                if (!value) pendingActivation = null
                backend
            }
            live?.visibilityChanged()
        }

    /**
     * Current OS color-scheme preference, tracked live and supplied to Compose so `isSystemInDarkTheme()` follows it.
     */
    public var systemTheme: WindowSystemTheme by mutableStateOf(WindowSystemTheme.Unknown)
        internal set

    /** OS double-click interval in milliseconds (Windows `GetDoubleClickTime`, Linux XDG Portal). */
    public var doubleClickTimeoutMillis: Long by mutableStateOf(400L)
        internal set

    /** OS double-click spatial tolerance in physical pixels (Windows `SM_CXDOUBLECLK`/`SM_CYDOUBLECLK`, Linux XDG Portal). */
    public var doubleClickSizePx: IntSize by mutableStateOf(IntSize(8, 8))
        internal set

    /**
     * `true` when the window is decorated and the compositor does not provide server-side title bars
     * (e.g. GNOME/Mutter on Wayland), so client-side window chrome should be rendered.
     */
    public var usesClientSideDecorations: Boolean by mutableStateOf(false)
        internal set

    /**
     * Shows this window if it is hidden and asks the OS/compositor to raise and activate it. Hiding the window
     * before the request is carried out cancels it.
     *
     * On Wayland, pass an `xdg-activation-v1` [activationToken] forwarded from a launcher or second instance; if it
     * is `null`, an `XDG_ACTIVATION_TOKEN` present at launch is used once. On Windows the taskbar button flashes
     * when the OS denies foreground focus.
     *
     * Activation is best-effort by platform design; observe [isFocused] for confirmed focus.
     */
    public fun bringToFront(activationToken: String? = null) {
        val request: ActivationRequest
        val live = synchronized(lock) {
            requestVisibility(true)
            request = ActivationRequest(activationToken, visibility.hideCount)
            if (backend == null) pendingActivation = request
            backend
        }
        live?.bringToFront(request)
    }

    /** Limits the client area size in physical pixels. A maximum of `0` means unlimited. */
    public fun setMinMaxSizePx(minWidthPx: Int = 0, minHeightPx: Int = 0, maxWidthPx: Int = 0, maxHeightPx: Int = 0) {
        require(minWidthPx >= 0 && minHeightPx >= 0 && maxWidthPx >= 0 && maxHeightPx >= 0) {
            "Min/max dimensions must be non-negative"
        }
        require(maxWidthPx == 0 || maxWidthPx >= minWidthPx) { "maxWidthPx $maxWidthPx < minWidthPx $minWidthPx" }
        require(maxHeightPx == 0 || maxHeightPx >= minHeightPx) { "maxHeightPx $maxHeightPx < minHeightPx $minHeightPx" }
        val limits = WindowSizeLimits(minWidthPx, minHeightPx, maxWidthPx, maxHeightPx)
        sizeLimits = limits
        liveBackend()?.setMinMaxSize(limits)
    }

    /** Sets the window icon from tightly packed 8-bit BGRA pixels. */
    public fun setIconBgra(bgraPixels: ByteArray, width: Int, height: Int) {
        require(width in 1..MAX_ICON_DIMENSION && height in 1..MAX_ICON_DIMENSION) {
            "Icon dimensions must be in 1..$MAX_ICON_DIMENSION, got ${width}x$height"
        }
        val requiredBytes = width * height * 4
        require(bgraPixels.size >= requiredBytes) {
            "BGRA buffer too small (${bgraPixels.size} bytes) for ${width}x$height (need $requiredBytes)"
        }
        val icon = WindowIcon(bgraPixels.copyOf(requiredBytes), width, height)
        this.icon = icon
        liveBackend()?.setIcon(icon)
    }

    /**
     * Returns the live placement, which must be read on the UI thread. Without a window it returns the placement the
     * next window will start with: the one the last window closed with or the last [restorePlacement], whichever is
     * newer, or `null` if there is neither.
     */
    public fun capturePlacement(): WindowPlacementSnapshot? =
        liveBackend()?.capturePlacement() ?: retainedPlacement()

    /**
     * Moves the window to [snapshot]. Before [runDirectCompositionWindow] this sets the initial placement, which
     * overrides the size and position in [DirectCompositionConfig].
     */
    public fun restorePlacement(snapshot: WindowPlacementSnapshot) {
        require(snapshot.width > 0 && snapshot.height > 0) {
            "Placement dimensions must be > 0, got ${snapshot.width}x${snapshot.height}"
        }
        placementModeState = snapshot.mode
        val live = synchronized(lock) {
            if (backend == null) {
                retainedPlacement = snapshot
                pendingBounds = null
            }
            backend
        }
        live?.restorePlacement(snapshot)
    }

    /**
     * Resizes the client area, in physical pixels. `Int.MIN_VALUE` keeps the current [x] or [y]; both are ignored on
     * Wayland. While the window is maximized or fullscreen this changes the rectangle it later returns to.
     */
    public fun setClientBoundsPx(x: Int = Int.MIN_VALUE, y: Int = Int.MIN_VALUE, widthPx: Int, heightPx: Int) {
        require(widthPx > 0 && heightPx > 0) { "Client dimensions must be > 0, got ${widthPx}x$heightPx" }
        val bounds = WindowClientBounds(x, y, widthPx, heightPx)
        val live = synchronized(lock) {
            if (backend == null) pendingBounds = bounds
            backend
        }
        live?.setClientBounds(bounds)
    }

    /** Closes the window. Does nothing when no window is running, so it does not stop a later one from starting. */
    public fun close() {
        liveBackend()?.close()
    }

    /**
     * Sends every later request to [backend] and hands over the one-shot requests made before it existed. They stay
     * here until [onStarted], so that a retry after a failed start still finds them.
     */
    internal fun attach(backend: WindowBackend): PreWindowRequests = synchronized(lock) {
        this.backend = backend
        PreWindowRequests(pendingBounds, pendingActivation)
    }

    internal fun onStarted() {
        synchronized(lock) {
            pendingBounds = null
            pendingActivation = null
        }
    }

    /** [finalPlacement] is `null` when the window failed to start. */
    internal fun detach(finalPlacement: WindowPlacementSnapshot?) {
        synchronized(lock) {
            backend = null
            if (finalPlacement != null) retainedPlacement = finalPlacement
        }
        isFocused = false
    }

    internal fun retainedPlacement(): WindowPlacementSnapshot? =
        synchronized(lock) { retainedPlacement }?.copy(mode = placementModeState)

    /** Records the mode the OS reports, which also replaces a request it did not follow. */
    internal fun onPlacementModeConfirmed(mode: WindowPlacementMode) {
        placementModeState = mode
        confirmedPlacementMode = mode
    }

    private fun liveBackend(): WindowBackend? = synchronized(lock) { backend }

    private fun requestVisibility(visible: Boolean) {
        visibleState = visible
        visibility = VisibilityRequest(visible, visibility.hideCount + if (visible) 0 else 1)
    }

    private companion object {
        const val MAX_ICON_DIMENSION: Int = 4096
    }
}
