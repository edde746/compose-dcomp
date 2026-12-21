package dev.composedcomp

import dev.composedcomp.internal.DcompAbi
import dev.composedcomp.internal.DcompNative
import dev.composedcomp.internal.Win32UiDispatcher
import kotlinx.coroutines.Runnable
import java.lang.foreign.MemorySegment
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Built-in D3D12/DXGI synthetic underlay producer (separate D3D12 command queue + composition
 * swapchain) for demonstrating and verifying atomic multi-plane compositing without external
 * video decoders.
 *
 * Its producer calls ([renderFrame], [resize], [presentCount]) run on any thread under the surface's own lock; its
 * native destruction always runs on the window's UI thread, ordered with the planes it may be attached to.
 */
public class SyntheticUnderlaySurface internal constructor(
    private val native: DcompNative,
    private val handle: MemorySegment,
    private val ui: Win32UiDispatcher,
    private val onClosed: ((SyntheticUnderlaySurface) -> Unit)? = null,
) : AutoCloseable {

    private val lock = Any()
    // Guarded by lock.
    private var closed = false
    private var lost = false
    private var finalPresentCount = 0L
    // UI thread only.
    private var destroyed = false

    @UnsafeNativeHandleApi
    public val swapChainHandle: Long
        get() = synchronized(lock) { if (closed || lost) 0L else native.synthGetSwapchain(handle) }

    public val presentCount: Long
        get() = synchronized(lock) {
            if (!closed && !lost) finalPresentCount = native.synthGetPresentCount(handle)
            finalPresentCount
        }

    public fun resize(widthPx: Int, heightPx: Int) {
        synchronized(lock) {
            if (closed || lost) return
            val res = native.synthResize(handle, widthPx.coerceAtLeast(1), heightPx.coerceAtLeast(1))
            if (res != DcompAbi.OK && res != DcompAbi.ERR_DEVICE_LOST) {
                error("dcomp_synth_underlay_resize failed: ${DcompAbi.resultName(res)}")
            }
        }
    }

    public fun renderFrame(phaseSeconds: Float): Boolean {
        synchronized(lock) {
            if (closed || lost) return false
            return native.synthRenderFrame(handle, phaseSeconds) == DcompAbi.OK
        }
    }

    /** The window was lost or failed (UI thread): the producer's calls become no-ops; destruction still runs. */
    internal fun markLost() {
        synchronized(lock) { lost = true }
    }

    override fun close() {
        if (!stopProducing()) return
        if (ui.isOnUiThread()) {
            destroy()
        } else {
            // Once the UI thread is gone, its teardown has destroyed this surface (destroyOnUiThread).
            ui.dispatch(EmptyCoroutineContext, Runnable { destroy() })
        }
    }

    /** Teardown's close (UI thread): stops the producer and destroys the surface, whoever closed it first. */
    internal fun destroyOnUiThread() {
        stopProducing()
        destroy()
    }

    /** False when already closed. Waits for a producer call in flight. */
    private fun stopProducing(): Boolean = synchronized(lock) {
        if (closed) return false
        if (!lost) finalPresentCount = native.synthGetPresentCount(handle)
        closed = true
        true
    }

    private fun destroy() {
        if (destroyed) return
        destroyed = true
        native.synthDestroy(handle)
        onClosed?.invoke(this)
    }
}
