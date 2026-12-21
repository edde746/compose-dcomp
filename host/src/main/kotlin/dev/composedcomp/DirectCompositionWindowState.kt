package dev.composedcomp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * OS color-scheme preference reported by the native host (Windows registry / Linux XDG Desktop Portal).
 */
public enum class WindowSystemTheme {
    Unknown,
    Light,
    Dark,
}

/**
 * Which of a window's icons [DirectCompositionWindowState.setIconBgra] replaces.
 *
 * - Windows: the window's two icon slots. [Small] is `ICON_SMALL`, which the title bar shows (`SM_CXSMICON`, 16 px at
 *   100 %); [Big] is `ICON_BIG`, which the taskbar button and Alt+Tab show (`SM_CXICON`, 32 px at 100 %); [Both] sets
 *   the two from one image. Which slot the shell shows where, and how it scales it, is the shell's choice.
 * - Wayland: a toplevel has one icon, set through `xdg_toplevel_icon_v1` when the compositor offers it (otherwise the
 *   call changes nothing). [Small] leaves it as it is; [Big] and [Both] replace it.
 */
public enum class WindowIconSize {
    Both,
    Small,
    Big,
}

/**
 * Window placement states supported by the native Win32 host.
 */
public enum class WindowPlacementMode {
    Normal,
    Minimized,
    Maximized,
    Fullscreen,
}

/**
 * Serializable Win32 window placement snapshot for save/restore across sessions.
 */
public data class WindowPlacementSnapshot(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val mode: WindowPlacementMode,
)

/**
 * Live frame and presentation telemetry recorded by the DirectComposition host.
 *
 * [composePresentCount] and [lastFrameNanos] advance only when a Compose frame is actually drawn
 * and presented. [parentCommitCount] and [lastCommitNanos] advance on every successful parent
 * compositor commit, including bare `requestCommit()` commits when Compose UI is static.
 */
public data class FrameTelemetry(
    public val composePresentCount: Long = 0L,
    public val syncResizeCount: Long = 0L,
    public val lastFrameNanos: Long = 0L,
    public val isWarpAdapter: Boolean = false,
    public val adapterName: String = "",
    public val parentCommitCount: Long = 0L,
    public val lastCommitNanos: Long = 0L,
)

/**
 * Observable Compose state controller for a DirectComposition window.
 *
 * Properties that change only on discrete window/device transitions ([title], [placementMode],
 * [alwaysOnTop], [darkTitleBar], [sizePx], [dpiScale], [isFocused], [adapterName], [isWarpAdapter],
 * [syncResizeCount]) are Compose snapshot-observable.
 *
 * High-frequency per-frame counters ([telemetry], [composePresentCount]) are volatile non-snapshot
 * reads so observing telemetry never causes self-invalidating Compose recompositions when idle.
 */
public class DirectCompositionWindowState(
    initialTitle: String = "Compose DirectComposition",
    initialPlacementMode: WindowPlacementMode = WindowPlacementMode.Normal,
    initialAlwaysOnTop: Boolean = false,
    initialDarkTitleBar: Boolean = true,
) {
    private var titleState by mutableStateOf(initialTitle)
    private var placementModeState by mutableStateOf(initialPlacementMode)
    private var confirmedPlacementModeState by mutableStateOf(initialPlacementMode)
    private var alwaysOnTopState by mutableStateOf(initialAlwaysOnTop)
    private var darkTitleBarState by mutableStateOf(initialDarkTitleBar)
    private var sizePxState by mutableStateOf(IntSize.Zero)
    private var dpiScaleState by mutableFloatStateOf(1f)
    private var focusedState by mutableStateOf(false)
    private var adapterNameState by mutableStateOf("")
    private var isWarpAdapterState by mutableStateOf(false)
    private var syncResizeCountState by mutableLongStateOf(0L)
    private var visibleState by mutableStateOf(true)
    private var systemThemeState by mutableStateOf(WindowSystemTheme.Unknown)
    private var shellThemeState by mutableStateOf(WindowSystemTheme.Unknown)
    private var doubleClickTimeoutMillisState by mutableLongStateOf(400L)
    private var doubleClickSizePxState by mutableStateOf(IntSize(8, 8))
    private var usesClientSideDecorationsState by mutableStateOf(false)

    @Volatile
    private var latestTelemetry: FrameTelemetry = FrameTelemetry()

    internal var onTitleChanged: ((String) -> Unit)? = null
    internal var onPlacementModeChanged: ((WindowPlacementMode) -> Unit)? = null
    internal var onAlwaysOnTopChanged: ((Boolean) -> Unit)? = null
    internal var onDarkTitleBarChanged: ((Boolean) -> Unit)? = null
    internal var onMinMaxSizeChanged: ((Int, Int, Int, Int) -> Unit)? = null
    internal var onSetIconBgra: ((ByteArray, Int, Int, WindowIconSize) -> Unit)? = null
    internal var onCapturePlacement: (() -> WindowPlacementSnapshot?)? = null
    internal var onRestorePlacement: ((WindowPlacementSnapshot) -> Unit)? = null
    internal var onRequestClose: (() -> Unit)? = null
    internal var onSetBoundsPx: ((Int, Int, Int, Int) -> Unit)? = null
    internal var onVisibleChanged: ((Boolean) -> Unit)? = null
    internal var onBringToFront: ((String?) -> Unit)? = null

    public var title: String
        get() = titleState
        set(value) {
            if (titleState != value) {
                titleState = value
                onTitleChanged?.invoke(value)
            }
        }

    /**
     * Requested or active window placement mode.
     *
     * On Wayland, compositor state transitions (such as entering or exiting fullscreen) are
     * asynchronous; observe [confirmedPlacementMode] for the compositor-confirmed placement mode
     * applied with `xdg_surface.configure`.
     */
    public var placementMode: WindowPlacementMode
        get() = placementModeState
        set(value) {
            if (placementModeState != value) {
                placementModeState = value
                onPlacementModeChanged?.invoke(value)
            }
        }

    /**
     * Most recent OS/compositor-confirmed window placement mode (synchronized with `xdg_surface.configure`
     * on Wayland and `WM_SIZE` / placement transitions on Windows). Client-side window chrome follows
     * this state so title bars and borders never shift before the compositor applies the new size.
     */
    public val confirmedPlacementMode: WindowPlacementMode
        get() = confirmedPlacementModeState

    public var alwaysOnTop: Boolean
        get() = alwaysOnTopState
        set(value) {
            if (alwaysOnTopState != value) {
                alwaysOnTopState = value
                onAlwaysOnTopChanged?.invoke(value)
            }
        }

    public var darkTitleBar: Boolean
        get() = darkTitleBarState
        set(value) {
            if (darkTitleBarState != value) {
                darkTitleBarState = value
                onDarkTitleBarChanged?.invoke(value)
            }
        }

    public val sizePx: IntSize
        get() = sizePxState

    public val dpiScale: Float
        get() = dpiScaleState

    public val sizeDp: DpSize
        get() = DpSize((sizePxState.width / dpiScaleState).dp, (sizePxState.height / dpiScaleState).dp)

    public val isFocused: Boolean
        get() = focusedState

    public val adapterName: String
        get() = adapterNameState

    public val isWarpAdapter: Boolean
        get() = isWarpAdapterState

    public val syncResizeCount: Long
        get() = syncResizeCountState

    public val composePresentCount: Long
        get() = latestTelemetry.composePresentCount

    public val telemetry: FrameTelemetry
        get() = latestTelemetry

    /** Whether the window is currently visible (set to `false` to hide, `true` to show). */
    public var isVisible: Boolean
        get() = visibleState
        set(value) {
            if (visibleState != value) {
                visibleState = value
            }
            onVisibleChanged?.invoke(value)
        }

    /**
     * Current OS color-scheme preference ([WindowSystemTheme.Dark], [WindowSystemTheme.Light], or
     * [WindowSystemTheme.Unknown]), tracked live from Windows registry / Linux XDG Desktop Portal and
     * automatically supplied to Compose so `isSystemInDarkTheme()` stays synchronized with zero polling.
     */
    public val systemTheme: WindowSystemTheme
        get() = systemThemeState

    /**
     * The OS shell's own colour scheme, tracked live as [systemTheme] is: on Windows the taskbar's and Start's
     * (`SystemUsesLightTheme`), which the user can set apart from the apps' ([systemTheme], `AppsUseLightTheme`), and
     * which an icon on the taskbar is seen against; on Linux the same as [systemTheme]. Compose's
     * `isSystemInDarkTheme()` follows [systemTheme]; this one is for what the shell shows, such as the window's icons.
     */
    public val shellTheme: WindowSystemTheme
        get() = shellThemeState

    /** OS double-click interval in milliseconds (Windows `GetDoubleClickTime`, Linux XDG Portal). */
    public val doubleClickTimeoutMillis: Long
        get() = doubleClickTimeoutMillisState

    /** OS double-click spatial tolerance in physical pixels (Windows `SM_CXDOUBLECLK`/`SM_CYDOUBLECLK`, Linux XDG Portal). */
    public val doubleClickSizePx: IntSize
        get() = doubleClickSizePxState

    /**
     * `true` when the window is decorated and the compositor does not provide server-side title bars
     * (e.g. GNOME/Mutter on Wayland), so client-side window chrome should be rendered.
     */
    public val usesClientSideDecorations: Boolean
        get() = usesClientSideDecorationsState

    /**
     * Requests the OS/compositor to raise and activate this window.
     *
     * On Wayland, pass an explicit `xdg-activation-v1` [activationToken] forwarded from a launcher or
     * second instance (if `null`, an `XDG_ACTIVATION_TOKEN` consumed at launch is used once; otherwise
     * the request is best-effort). If the surface is currently unmapped or awaiting an async remap
     * configure, the token is queued and submitted as soon as the surface maps.
     * On Windows, attempts `SetForegroundWindow` and falls back to `FlashWindowEx` taskbar attention
     * when the OS denies foreground focus.
     *
     * Activation is asynchronous/best-effort by platform design; observe [isFocused] for confirmed focus.
     */
    public fun bringToFront(activationToken: String? = null) {
        onBringToFront?.invoke(activationToken)
    }

    public fun setMinMaxSizePx(minWidthPx: Int = 0, minHeightPx: Int = 0, maxWidthPx: Int = 0, maxHeightPx: Int = 0) {
        require(minWidthPx >= 0 && minHeightPx >= 0 && maxWidthPx >= 0 && maxHeightPx >= 0) {
            "Min/max dimensions must be non-negative"
        }
        onMinMaxSizeChanged?.invoke(minWidthPx, minHeightPx, maxWidthPx, maxHeightPx)
    }

    /**
     * Sets both of the window's icons ([WindowIconSize.Both]) to [bgraPixels], as the sized overload does.
     *
     * With the sized overload beside it, an untyped callable reference (`val setter = state::setIconBgra`) is
     * ambiguous; give it the function type it needs: `val setter: (ByteArray, Int, Int) -> Unit = state::setIconBgra`.
     */
    public fun setIconBgra(bgraPixels: ByteArray, width: Int, height: Int) {
        setIconBgra(bgraPixels, width, height, WindowIconSize.Both)
    }

    /**
     * Sets the window's [size] icon ([WindowIconSize]) to [bgraPixels], `width × height` straight-alpha BGRA.
     *
     * The image is handed over at its own size, which the shell scales to whatever size it shows the icon at: on
     * Windows, give each slot an image of its metric at the window's DPI (`SM_CXSMICON` for [WindowIconSize.Small],
     * `SM_CXICON` for [WindowIconSize.Big]; 16 and 32 px at 100 %) and set it again when [dpiScale] changes. On Wayland
     * a non-square image is centred in a transparent square, as `xdg_toplevel_icon_v1` takes square buffers only, and
     * the call changes nothing on a compositor without that protocol.
     */
    public fun setIconBgra(bgraPixels: ByteArray, width: Int, height: Int, size: WindowIconSize) {
        require(width in 1..MAX_ICON_DIMENSION && height in 1..MAX_ICON_DIMENSION) {
            "Icon dimensions must be in 1..$MAX_ICON_DIMENSION, got ${width}x${height}"
        }
        val requiredBytes = width.toLong() * height.toLong() * 4L
        require(bgraPixels.size.toLong() >= requiredBytes) {
            "BGRA buffer too small (${bgraPixels.size} bytes) for ${width}x${height} (need $requiredBytes)"
        }
        onSetIconBgra?.invoke(bgraPixels, width, height, size)
    }

    public fun capturePlacement(): WindowPlacementSnapshot =
        onCapturePlacement?.invoke() ?: WindowPlacementSnapshot(0, 0, sizePxState.width, sizePxState.height, placementModeState)

    public fun restorePlacement(snapshot: WindowPlacementSnapshot) {
        placementModeState = snapshot.mode
        onRestorePlacement?.invoke(snapshot)
    }

    public fun setClientBoundsPx(x: Int = Int.MIN_VALUE, y: Int = Int.MIN_VALUE, widthPx: Int, heightPx: Int) {
        require(widthPx > 0 && heightPx > 0) { "Client dimensions must be > 0, got ${widthPx}x${heightPx}" }
        onSetBoundsPx?.invoke(x, y, widthPx, heightPx)
    }

    public fun close() {
        onRequestClose?.invoke()
    }

    internal fun clearNativeHooks() {
        onTitleChanged = null
        onPlacementModeChanged = null
        onAlwaysOnTopChanged = null
        onDarkTitleBarChanged = null
        onMinMaxSizeChanged = null
        onSetIconBgra = null
        onCapturePlacement = null
        onRestorePlacement = null
        onRequestClose = null
        onSetBoundsPx = null
        onVisibleChanged = null
        onBringToFront = null
    }

    internal fun syncInitialFlags(darkTitleBar: Boolean, alwaysOnTop: Boolean) {
        darkTitleBarState = darkTitleBar
        alwaysOnTopState = alwaysOnTop
    }

    internal fun updateNativeMetrics(widthPx: Int, heightPx: Int, dpi: Float) {
        sizePxState = IntSize(widthPx, heightPx)
        dpiScaleState = dpi
    }

    internal fun updateFocus(focused: Boolean) {
        focusedState = focused
    }

    internal fun updatePlacementModeFromNative(mode: WindowPlacementMode) {
        placementModeState = mode
        confirmedPlacementModeState = mode
    }

    internal fun updateRequestedPlacementModeOnly(mode: WindowPlacementMode) {
        placementModeState = mode
    }

    internal fun updateConfirmedPlacementModeFromNative(mode: WindowPlacementMode) {
        confirmedPlacementModeState = mode
    }

    internal fun updateAdapterInfo(name: String, warp: Boolean) {
        adapterNameState = name
        isWarpAdapterState = warp
    }

    internal fun updateSyncResizeCount(count: Long) {
        syncResizeCountState = count
    }

    internal fun updateTelemetry(telemetry: FrameTelemetry) {
        latestTelemetry = telemetry
    }

    internal fun updateVisibleFromHost(visible: Boolean) {
        if (visibleState != visible) {
            visibleState = visible
        }
    }

    internal fun updateSystemTheme(theme: WindowSystemTheme) {
        systemThemeState = theme
    }

    internal fun updateShellTheme(theme: WindowSystemTheme) {
        shellThemeState = theme
    }

    internal fun updateDoubleClickTimeoutMillis(timeoutMs: Long) {
        doubleClickTimeoutMillisState = timeoutMs.coerceIn(100L, 2000L)
    }

    internal fun updateDoubleClickSizePx(sizePx: IntSize) {
        doubleClickSizePxState = IntSize(sizePx.width.coerceAtLeast(1), sizePx.height.coerceAtLeast(1))
    }

    internal fun updateUsesClientSideDecorations(usesCsd: Boolean) {
        usesClientSideDecorationsState = usesCsd
    }

    private companion object {
        const val MAX_ICON_DIMENSION: Int = 4096
    }
}
