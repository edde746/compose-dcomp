package dev.composedcomp.testkit

import dev.composedcomp.CompositionPlane
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.UnsafeNativeHandleApi
import java.lang.foreign.MemorySegment

/**
 * Animated test pattern (moving bars inside a 4 px green border) that stands in for a video decoder or 3D renderer.
 * It drives a [CompositionPlane] through the same public handles any external renderer uses.
 *
 * [create], [resize] and [close] run on the UI thread; [renderFrame] may run on any thread. Close the surface before
 * its plane.
 */
@OptIn(UnsafeNativeHandleApi::class)
public class SyntheticSurface private constructor(
    private val scope: DirectCompositionWindowScope,
    private val plane: CompositionPlane,
    private var widthPx: Int,
    private var heightPx: Int,
) : AutoCloseable {
    private val lock = Any()
    private var handle: MemorySegment? = null
    private var retiredPresents = 0L
    private var lastPhase = 0f
    private var lifecycle: AutoCloseable? = null

    /** The `IDXGISwapChain*` on Windows; 0 on Wayland and once closed. */
    @UnsafeNativeHandleApi
    public val swapChainHandle: Long
        get() = synchronized(lock) { handle?.takeIf { TestkitNative.isWindows }?.let(TestkitNative::swapchain) ?: 0L }

    /** Frames presented so far, across graphics recreation. */
    public val presentCount: Long
        get() = synchronized(lock) { retiredPresents + (handle?.let(TestkitNative::presentCount) ?: 0L) }

    /**
     * Resizes the content and redraws it, so it lands in the same frame as the plane geometry change. Call it for every
     * geometry change: on Wayland a new crop only takes effect with the next content commit, even at the same size.
     */
    public fun resize(widthPx: Int, heightPx: Int) {
        synchronized(lock) {
            if (widthPx == this.widthPx && heightPx == this.heightPx) {
                if (!TestkitNative.isWindows) handle?.let { TestkitNative.renderFrame(it, lastPhase) }
                return
            }
            val minWidth = minOf(this.widthPx, widthPx)
            val minHeight = minOf(this.heightPx, heightPx)
            this.widthPx = widthPx
            this.heightPx = heightPx
            val synth = handle ?: return
            // The declared content size may never exceed a committed buffer (fatal on Wayland): shrink before the
            // smaller buffer is presented, grow after the larger one.
            plane.setContentSizePx(minWidth, minHeight)
            if (TestkitNative.resize(synth, widthPx, heightPx) != TestkitNative.OK) return
            // The Windows producer presents its latest frame at the new size by itself.
            if (!TestkitNative.isWindows) TestkitNative.renderFrame(synth, lastPhase)
            if (minWidth != widthPx || minHeight != heightPx) {
                plane.setContentSizePx(widthPx, heightPx)
                if (!TestkitNative.isWindows) TestkitNative.renderFrame(synth, lastPhase)
            }
        }
    }

    /**
     * Draws and presents one frame. Returns `false` when closed or while the GPU device is lost. On Windows this only
     * requests the frame; with software rendering it is presented once the window is visible and not minimized.
     */
    public fun renderFrame(phaseSeconds: Float): Boolean = synchronized(lock) {
        lastPhase = phaseSeconds
        val synth = handle ?: return false
        TestkitNative.renderFrame(synth, phaseSeconds) == TestkitNative.OK
    }

    override fun close() {
        lifecycle?.close()
        lifecycle = null
        release()
    }

    private fun acquire() {
        synchronized(lock) {
            plane.setContentSizePx(widthPx, heightPx)
            if (TestkitNative.isWindows) {
                val synth = TestkitNative.create(scope.nativeSurfaceHandle, scope.d3d12DeviceHandle, widthPx, heightPx)
                handle = synth
                plane.attachDxgiSwapChain(TestkitNative.swapchain(synth))
            } else {
                handle = TestkitNative.create(scope.nativeDisplayHandle, plane.nativeVisualHandle, widthPx, heightPx)
            }
        }
    }

    private fun release() {
        synchronized(lock) {
            val synth = handle ?: return
            handle = null
            retiredPresents += TestkitNative.presentCount(synth)
            if (TestkitNative.isWindows) plane.attachDxgiSwapChain(0L)
            TestkitNative.destroy(synth)
        }
    }

    public companion object {
        /** Creates the producer, attaches it to [plane] and keeps it attached across GPU device loss. */
        public fun create(
            scope: DirectCompositionWindowScope,
            plane: CompositionPlane,
            widthPx: Int,
            heightPx: Int,
        ): SyntheticSurface {
            require(widthPx > 0 && heightPx > 0) { "Size must be > 0, got ${widthPx}x$heightPx" }
            val surface = SyntheticSurface(scope, plane, widthPx, heightPx)
            surface.acquire()
            // The Wayland producer draws wl_shm buffers and holds nothing that dies with the GPU context.
            if (TestkitNative.isWindows) {
                // Every object created from the old ID3D12Device must be gone before the host creates a new one:
                // while a removed device is still referenced, D3D12CreateDevice keeps failing for that adapter.
                surface.lifecycle = scope.addGraphicsLifecycleListener(
                    onBeforeRelease = surface::release,
                    onAfterRecreate = {
                        surface.acquire()
                        surface.renderFrame(surface.lastPhase)
                    },
                )
            }
            return surface
        }
    }
}
