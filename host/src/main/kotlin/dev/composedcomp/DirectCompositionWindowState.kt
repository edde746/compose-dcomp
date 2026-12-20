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
 */
public data class FrameTelemetry(
    public val composePresentCount: Long = 0L,
    public val syncResizeCount: Long = 0L,
    public val lastFrameNanos: Long = 0L,
    public val isWarpAdapter: Boolean = false,
    public val adapterName: String = "",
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
    private var alwaysOnTopState by mutableStateOf(initialAlwaysOnTop)
    private var darkTitleBarState by mutableStateOf(initialDarkTitleBar)
    private var sizePxState by mutableStateOf(IntSize.Zero)
    private var dpiScaleState by mutableFloatStateOf(1f)
    private var focusedState by mutableStateOf(false)
    private var adapterNameState by mutableStateOf("")
    private var isWarpAdapterState by mutableStateOf(false)
    private var syncResizeCountState by mutableLongStateOf(0L)

    @Volatile
    private var latestTelemetry: FrameTelemetry = FrameTelemetry()

    internal var onTitleChanged: ((String) -> Unit)? = null
    internal var onPlacementModeChanged: ((WindowPlacementMode) -> Unit)? = null
    internal var onAlwaysOnTopChanged: ((Boolean) -> Unit)? = null
    internal var onDarkTitleBarChanged: ((Boolean) -> Unit)? = null
    internal var onMinMaxSizeChanged: ((Int, Int, Int, Int) -> Unit)? = null
    internal var onSetIconBgra: ((ByteArray, Int, Int) -> Unit)? = null
    internal var onCapturePlacement: (() -> WindowPlacementSnapshot)? = null
    internal var onRestorePlacement: ((WindowPlacementSnapshot) -> Unit)? = null
    internal var onRequestClose: (() -> Unit)? = null
    internal var onSetBoundsPx: ((Int, Int, Int, Int) -> Unit)? = null

    public var title: String
        get() = titleState
        set(value) {
            if (titleState != value) {
                titleState = value
                onTitleChanged?.invoke(value)
            }
        }

    public var placementMode: WindowPlacementMode
        get() = placementModeState
        set(value) {
            if (placementModeState != value) {
                placementModeState = value
                onPlacementModeChanged?.invoke(value)
            }
        }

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

    public fun setMinMaxSizePx(minWidthPx: Int = 0, minHeightPx: Int = 0, maxWidthPx: Int = 0, maxHeightPx: Int = 0) {
        require(minWidthPx >= 0 && minHeightPx >= 0 && maxWidthPx >= 0 && maxHeightPx >= 0) {
            "Min/max dimensions must be non-negative"
        }
        onMinMaxSizeChanged?.invoke(minWidthPx, minHeightPx, maxWidthPx, maxHeightPx)
    }

    public fun setIconBgra(bgraPixels: ByteArray, width: Int, height: Int) {
        require(width in 1..MAX_ICON_DIMENSION && height in 1..MAX_ICON_DIMENSION) {
            "Icon dimensions must be in 1..$MAX_ICON_DIMENSION, got ${width}x${height}"
        }
        val requiredBytes = width.toLong() * height.toLong() * 4L
        require(bgraPixels.size.toLong() >= requiredBytes) {
            "BGRA buffer too small (${bgraPixels.size} bytes) for ${width}x${height} (need $requiredBytes)"
        }
        onSetIconBgra?.invoke(bgraPixels, width, height)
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

    private companion object {
        const val MAX_ICON_DIMENSION: Int = 4096
    }
}
