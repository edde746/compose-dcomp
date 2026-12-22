package dev.composedcomp

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import dev.composedcomp.internal.DcompAbi
import dev.composedcomp.internal.DcompNative
import dev.composedcomp.internal.Win32UiDispatcher
import java.lang.foreign.MemorySegment

/**
 * Hardware compositing layer relative to the Compose UI.
 */
public enum class CompositionPlaneLayer {
    /** Behind the Compose surface, visible wherever Compose leaves its pixels transparent. */
    Underlay,
    /** Above the Compose surface. */
    Overlay,
}

/**
 * A hardware-composited plane that an external renderer (video player, 3D engine) fills with content: a
 * DirectComposition visual on Windows, a subsurface on Wayland. Create one with
 * [DirectCompositionWindowScope.createPlane].
 *
 * Use it on the UI thread. Changes become visible atomically with the next Compose frame or
 * [DirectCompositionWindowScope.requestCommit]. Bounds, content size and visibility survive a graphics device loss;
 * the attached swapchain does not, see [DirectCompositionWindowScope.addGraphicsLifecycleListener].
 */
public sealed interface CompositionPlane : AutoCloseable {
    public val layer: CompositionPlaneLayer
    public var isVisible: Boolean

    /** Sets the rectangle and clip in window coordinates, in physical pixels. */
    public fun setBounds(boundsPx: Rect, clipPx: Rect = boundsPx)

    /**
     * Declares the size of the renderer's content in its own pixels. The content is then scaled to the plane bounds
     * and cropped to the clip. With the default of 0x0 (unknown), Windows shows it unscaled, while Wayland stretches
     * it to the bounds and cannot crop it.
     *
     * On Wayland this size must never exceed a buffer committed afterwards; a larger one is a protocol error that
     * ends the connection, and with it the window. To shrink, call this before committing the smaller buffer; to
     * grow, call it after committing the larger one.
     */
    public fun setContentSizePx(width: Int, height: Int)

    /**
     * Raw `IDCompositionVisual2*` on Windows, `wl_surface*` on Wayland; 0 once the plane is closed or its window has
     * ended. Readable from any thread.
     *
     * Windows: the handle changes when graphics are recreated. References to the old visual must be released in
     * `onBeforeRelease` ([DirectCompositionWindowScope.addGraphicsLifecycleListener]).
     *
     * Wayland: the renderer alone attaches buffers to this surface and commits it, on
     * [DirectCompositionWindowScope.nativeDisplayHandle] and its own event queue. It must not create a `wp_viewport`
     * for it, because the host owns that. A new size or crop shows with the renderer's next commit, so redraw when
     * they change; doing it inside `onBoundsPxChanged` of [NativeUnderlayPlane] lands in the same frame.
     */
    @UnsafeNativeHandleApi
    public val nativeVisualHandle: Long

    /**
     * Shows an external `IDXGISwapChain*` (created via `CreateSwapChainForComposition`) in this plane; 0 detaches it.
     *
     * Windows only. On Wayland it throws: render into [nativeVisualHandle] instead.
     *
     * On the software adapter (WARP), Windows may take no frame from a window that is hidden or minimized. Present and
     * GPU waits of your swap chain can then block until it shows, so do them off the UI thread or hold frames until
     * then.
     */
    @UnsafeNativeHandleApi
    public fun attachDxgiSwapChain(swapChainPtr: Long)
}

internal class NativeCompositionPlane(
    private val native: DcompNative,
    private val handle: MemorySegment,
    override val layer: CompositionPlaneLayer,
    private val isWayland: Boolean,
    /** False once the window is lost, failed or closing: requests to the plane are then skipped. */
    private val isLive: () -> Boolean,
    private val dispatcher: Win32UiDispatcher,
    private val requireUiThread: () -> Unit,
    private val onVisualDirty: () -> Unit,
    private val onClosed: (NativeCompositionPlane) -> Unit,
) : CompositionPlane {

    private var closed = false
    private var visible = true
    private var bounds: Rect? = null
    private var clip: Rect? = null

    /** Composed [NativeUnderlayPlane]s for this plane; the last one positions it. A transition composes two. */
    val slots = ArrayList<PlaneSlot>()

    override var isVisible: Boolean
        get() = visible
        set(value) {
            if (closed || visible == value) return
            requireUiThread()
            if (!isLive()) return
            applied(native.setPlaneVisible(handle, value), "dcomp_plane_set_visible")
            visible = value
        }

    override fun setBounds(boundsPx: Rect, clipPx: Rect) {
        if (closed || (boundsPx == bounds && clipPx == clip)) return
        requireUiThread()
        if (!isLive()) return
        val result = native.setPlaneBounds(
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
        applied(result, "dcomp_plane_set_bounds")
        bounds = boundsPx
        clip = clipPx
    }

    override fun setContentSizePx(width: Int, height: Int) {
        require(width >= 0 && height >= 0) { "Content size must be non-negative, got ${width}x$height" }
        if (closed) return
        requireUiThread()
        if (!isLive()) return
        applied(native.setPlaneContentSize(handle, width, height), "dcomp_plane_set_content_size")
    }

    @UnsafeNativeHandleApi
    override val nativeVisualHandle: Long
        // On the UI thread, which is where the plane is destroyed.
        get() = dispatcher.callOnUiThread(0L) { if (closed || !isLive()) 0L else native.getPlaneNativeVisual(handle) }

    @UnsafeNativeHandleApi
    override fun attachDxgiSwapChain(swapChainPtr: Long) {
        if (isWayland) {
            throw UnsupportedOperationException(
                "attachDxgiSwapChain is Windows-only. On Wayland, render into the wl_surface from nativeVisualHandle."
            )
        }
        if (closed) return
        requireUiThread()
        if (!isLive()) return
        applied(native.setPlaneSwapchain(handle, swapChainPtr), "dcomp_plane_set_content_swapchain")
    }

    override fun close() {
        if (closed) return
        requireUiThread()
        closed = true
        onClosed(this)
        native.destroyPlane(handle)
        onVisualDirty()
    }

    private fun applied(result: Int, function: String) {
        check(result == DcompAbi.OK) { "$function failed: ${DcompAbi.resultName(result)}" }
        onVisualDirty()
    }
}

/**
 * Layout slot that a [CompositionPlane] follows (typically a [CompositionPlaneLayer.Underlay]).
 *
 * When [punchTransparentHole] is `true`, the Compose surface is cleared over this slot, so opaque Compose
 * backgrounds beneath it do not cover the underlay, while content drawn after it blends over the underlay.
 *
 * The plane covers the slot's rectangle in the window, including scaling by `graphicsLayer` ancestors, and is clipped
 * like the slot itself. Rotation is not supported: the plane then covers the bounding rectangle.
 *
 * [onBoundsPxChanged] receives the full unclipped rectangle in physical pixels whenever it or the visible part of it
 * changes. On Wayland a renderer that is paused must present its frame again then, even if the size is the same. While several slots for one plane are
 * composed, as during a transition, the plane follows the newest; it is hidden when the last one leaves.
 */
@Composable
public fun NativeUnderlayPlane(
    plane: CompositionPlane,
    modifier: Modifier = Modifier,
    punchTransparentHole: Boolean = true,
    onBoundsPxChanged: ((Rect) -> Unit)? = null,
) {
    val boundsCallback = rememberUpdatedState(onBoundsPxChanged)
    val slot = remember { PlaneSlot(boundsCallback) }

    DisposableEffect(plane) {
        slot.attach(plane as NativeCompositionPlane)
        onDispose { slot.detach(plane) }
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { coords ->
                slot.update(
                    plane = plane as NativeCompositionPlane,
                    bounds = coords.boundsInWindow(clipBounds = false),
                    clip = coords.boundsInWindow(),
                )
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

internal class PlaneSlot(private val onBoundsPxChanged: State<((Rect) -> Unit)?>) {
    private var bounds: Rect? = null
    private var clip: Rect? = null

    fun attach(plane: NativeCompositionPlane) {
        plane.slots.add(this)
        plane.isVisible = true
        takeOver(plane)
    }

    fun detach(plane: NativeCompositionPlane) {
        plane.slots.remove(this)
        val next = plane.slots.lastOrNull()
        if (next != null) next.takeOver(plane) else plane.isVisible = false
    }

    fun update(plane: NativeCompositionPlane, bounds: Rect, clip: Rect) {
        val changed = this.bounds != bounds || this.clip != clip
        this.bounds = bounds
        this.clip = clip
        if (plane.slots.lastOrNull() !== this) return
        plane.setBounds(boundsPx = bounds, clipPx = clip)
        if (changed) onBoundsPxChanged.value?.invoke(bounds)
    }

    /** Positions [plane] without waiting for a layout pass, which a plane swap or a leaving slot does not cause. */
    private fun takeOver(plane: NativeCompositionPlane) {
        val bounds = bounds ?: return
        plane.setBounds(boundsPx = bounds, clipPx = clip ?: bounds)
        onBoundsPxChanged.value?.invoke(bounds)
    }
}
