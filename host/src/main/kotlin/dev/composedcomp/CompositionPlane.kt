package dev.composedcomp

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import dev.composedcomp.internal.DcompAbi
import dev.composedcomp.internal.DcompNative
import dev.composedcomp.internal.Win32UiDispatcher
import java.lang.foreign.MemorySegment
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware compositing layer relative to the Compose UI swapchain visual.
 */
public enum class CompositionPlaneLayer {
    /** Composited in DWM hardware behind the premultiplied-alpha Compose visual. */
    Underlay,
    /** Composited in DWM hardware above the Compose visual. */
    Overlay,
}

/**
 * Represents a hardware-composited DirectComposition visual plane (`IDCompositionVisual2`)
 * attached to a [DirectCompositionWindowScope].
 *
 * Updates to [setBounds] and [isVisible] must be performed on the Win32 UI thread and are
 * committed atomically with the Compose swapchain frame via `IDCompositionDevice::Commit()`.
 */
public interface CompositionPlane : AutoCloseable {
    public val layer: CompositionPlaneLayer
    public var isVisible: Boolean

    /**
     * Updates the plane's window-space physical-pixel rectangle and clip rectangle.
     * Committed atomically with the current Compose frame.
     */
    public fun setBounds(boundsPx: Rect, clipPx: Rect = boundsPx)

    /**
     * Raw `IDCompositionVisual2*` pointer for external native renderers (e.g. `libmpv`, WebView2).
     */
    @UnsafeNativeHandleApi
    public val nativeVisualHandle: Long

    /**
     * Binds an external `IDXGISwapChain*` (created via `CreateSwapChainForComposition`) as this plane's content.
     */
    @UnsafeNativeHandleApi
    public fun attachDxgiSwapChain(swapChainPtr: Long)

    /**
     * Attaches an external `IDCompositionVisual*` as a child of this plane's visual.
     */
    @UnsafeNativeHandleApi
    public fun attachCompositionVisual(visualPtr: Long)
}

internal class NativeCompositionPlane(
    private val native: DcompNative,
    private val handle: MemorySegment,
    override val layer: CompositionPlaneLayer,
    /** The UI thread's window liveness: native requests for a lost or failed window are skipped. */
    private val isLive: () -> Boolean,
    private val ui: Win32UiDispatcher,
    private val assertUiThread: () -> Unit,
    private val onVisualDirty: () -> Unit,
    private val onClosed: (NativeCompositionPlane) -> Unit,
) : CompositionPlane {

    private val closed = AtomicBoolean(false)
    private var visibleFlag = true
    private var lastBounds: Rect? = null
    private var lastClip: Rect? = null

    override var isVisible: Boolean
        get() = visibleFlag
        set(value) {
            if (closed.get()) return
            assertUiThread()
            if (visibleFlag == value || !isLive()) return
            val res = native.setPlaneVisible(handle, value)
            if (res == DcompAbi.OK) {
                visibleFlag = value
                onVisualDirty()
            }
        }

    override fun setBounds(boundsPx: Rect, clipPx: Rect) {
        if (closed.get()) return
        assertUiThread()
        if (boundsPx == lastBounds && clipPx == lastClip) return
        if (!isLive()) return
        val res = native.setPlaneBounds(
            plane = handle,
            x = boundsPx.left,
            y = boundsPx.top,
            width = boundsPx.width.coerceAtLeast(0f),
            height = boundsPx.height.coerceAtLeast(0f),
            clipLeft = clipPx.left,
            clipTop = clipPx.top,
            clipRight = clipPx.right,
            clipBottom = clipPx.bottom,
        )
        if (res == DcompAbi.OK) {
            lastBounds = boundsPx
            lastClip = clipPx
            onVisualDirty()
        }
    }

    internal fun resetCachedBounds() {
        lastBounds = null
        lastClip = null
    }

    @UnsafeNativeHandleApi
    override val nativeVisualHandle: Long
        // Read on the UI thread, which owns the plane's lifetime (it's destroyed there).
        get() = ui.callOnUiThread(0L) { if (closed.get() || !isLive()) 0L else native.getPlaneNativeVisual(handle) }

    @UnsafeNativeHandleApi
    override fun attachDxgiSwapChain(swapChainPtr: Long) {
        if (closed.get()) return
        assertUiThread()
        if (!isLive()) return
        val res = native.setPlaneSwapchain(handle, swapChainPtr)
        check(res == DcompAbi.OK) { "dcomp_plane_set_content_swapchain failed: ${DcompAbi.resultName(res)}" }
        onVisualDirty()
    }

    @UnsafeNativeHandleApi
    override fun attachCompositionVisual(visualPtr: Long) {
        if (closed.get()) return
        assertUiThread()
        if (!isLive()) return
        val res = native.setPlaneVisual(handle, visualPtr)
        check(res == DcompAbi.OK) { "dcomp_plane_set_content_visual failed: ${DcompAbi.resultName(res)}" }
        onVisualDirty()
    }

    override fun close() {
        assertUiThread()
        if (!closed.compareAndSet(false, true)) return
        onClosed(this)
        native.destroyPlane(handle)
        onVisualDirty()
    }
}

/**
 * Reserves a layout slot in Compose backed by a hardware [CompositionPlane] (typically [CompositionPlaneLayer.Underlay]).
 *
 * When [punchTransparentHole] is `true`, clears the Compose surface over this slot's bounds with
 * `BlendMode.Clear` so opaque Compose backgrounds beneath this node do not occlude the hardware underlay,
 * while Compose elements drawn after this composable alpha-blend crisply over the underlay.
 *
 * Layout bounds and clip coordinates are synchronized in physical pixels and committed atomically
 * in the same `IDCompositionDevice::Commit()` as the Compose frame.
 */
@Composable
public fun NativeUnderlayPlane(
    plane: CompositionPlane,
    modifier: Modifier = Modifier,
    punchTransparentHole: Boolean = true,
    onBoundsPxChanged: ((Rect) -> Unit)? = null,
) {
    val lastBoundsState = remember { mutableStateOf<Pair<Rect, Rect>?>(null) }
    val lastReportedFullBounds = remember { mutableStateOf<Rect?>(null) }

    DisposableEffect(plane) {
        plane.isVisible = true
        // If `plane` was swapped without triggering a relayout, immediately sync cached layout bounds.
        lastBoundsState.value?.let { (full, clip) ->
            plane.setBounds(boundsPx = full, clipPx = clip)
            onBoundsPxChanged?.invoke(full)
        }
        onDispose {
            plane.isVisible = false
        }
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { coords ->
                val pos = coords.positionInWindow()
                val fullBounds = Rect(
                    left = pos.x,
                    top = pos.y,
                    right = pos.x + coords.size.width.toFloat(),
                    bottom = pos.y + coords.size.height.toFloat(),
                )
                val clipBounds = coords.boundsInWindow()
                lastBoundsState.value = fullBounds to clipBounds
                plane.setBounds(boundsPx = fullBounds, clipPx = clipBounds)
                if (lastReportedFullBounds.value != fullBounds) {
                    lastReportedFullBounds.value = fullBounds
                    onBoundsPxChanged?.invoke(fullBounds)
                }
            }
            .then(
                if (punchTransparentHole) {
                    Modifier.drawBehind {
                        drawRect(
                            color = Color.Transparent,
                            blendMode = BlendMode.Clear,
                        )
                    }
                } else {
                    Modifier
                }
            )
    )
}
