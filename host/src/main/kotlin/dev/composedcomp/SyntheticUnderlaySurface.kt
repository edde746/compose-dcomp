package dev.composedcomp

import dev.composedcomp.internal.DcompAbi
import dev.composedcomp.internal.Win32UiDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.EmptyCoroutineContext

/** The native synthetic underlay one [SyntheticUnderlaySurface] drives. */
internal interface SyntheticUnderlayNative {
    fun swapChain(): Long
    fun presentCount(): Long
    fun resize(widthPx: Int, heightPx: Int): Int
    fun renderFrame(phaseSeconds: Float): Int
    fun destroy()
}

/**
 * Built-in D3D12/DXGI synthetic underlay producer (separate D3D12 command queue + composition
 * swapchain) for demonstrating and verifying atomic multi-plane compositing without external
 * video decoders.
 *
 * On Windows the surface's GPU work runs on a thread of its own, so no call waits for the GPU or the compositor (which,
 * on WARP, may give no buffer back until the window shows):
 * - [renderFrame] asks for a frame and returns at once. True means the request was taken, not that a frame was
 *   presented: a frame the surface can't present yet is replaced by the next one asked for, and the latest is
 *   presented once the compositor gives a buffer back (on WARP, once the window is shown and not minimized). [presentCount] counts
 *   successful DXGI present submissions, not frames known to have reached the screen.
 * - [resize] waits 100 ms at most for the new size. Past that the surface applies the latest size itself, as soon as
 *   its earlier frames have run, and presents its latest frame at that size, with no further call.
 * - [close] returns at once; the surface releases its GPU objects once the frames it submitted have run. A surface
 *   closed with work in flight (in a DXGI call, or a GPU queue that hasn't run it) keeps its objects until that ends
 *   or the device is lost. While 4 such surfaces wait, in the whole process,
 *   [DirectCompositionWindowScope.createSyntheticUnderlay] fails (capacity pressure, not necessarily memory), on any
 *   window; surfaces already live can exceed that once closed.
 *
 * [renderFrame] and [presentCount] run on any thread under the surface's own lock. [resize] (which may move the
 * plane the surface is attached to) and the native destruction run on the window's UI thread, ordered with the
 * planes; from another thread [resize] waits for the UI thread, and is skipped once the window ends.
 */
public class SyntheticUnderlaySurface internal constructor(
    private val native: SyntheticUnderlayNative,
    private val ui: Win32UiDispatcher,
    private val onClosed: ((SyntheticUnderlaySurface) -> Unit)? = null,
) : AutoCloseable {

    private val lock = Any()
    // Guarded by lock.
    private var closed = false
    private var stopped = false
    private var finalPresentCount = 0L
    // UI thread only.
    private var destroyed = false

    @UnsafeNativeHandleApi
    public val swapChainHandle: Long
        get() = synchronized(lock) { if (closed || stopped) 0L else native.swapChain() }

    public val presentCount: Long
        get() = synchronized(lock) {
            if (!closed && !stopped) finalPresentCount = native.presentCount()
            finalPresentCount
        }

    public fun resize(widthPx: Int, heightPx: Int) {
        ui.callOnUiThread(Unit) {
            synchronized(lock) {
                if (closed || stopped) return@callOnUiThread
                val res = native.resize(widthPx.coerceAtLeast(1), heightPx.coerceAtLeast(1))
                if (res != DcompAbi.OK && res != DcompAbi.ERR_DEVICE_LOST) {
                    error("dcomp_synth_underlay_resize failed: ${DcompAbi.resultName(res)}")
                }
            }
        }
    }

    public fun renderFrame(phaseSeconds: Float): Boolean {
        synchronized(lock) {
            if (closed || stopped) return false
            return native.renderFrame(phaseSeconds) == DcompAbi.OK
        }
    }

    /**
     * The window's native work stopped (UI thread): waits for a frame in flight, then the producer's calls are no-ops.
     * Destruction still runs.
     */
    internal fun stopProducer() {
        synchronized(lock) {
            if (!closed && !stopped) finalPresentCount = native.presentCount()
            stopped = true
        }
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
        if (!stopped) finalPresentCount = native.presentCount()
        closed = true
        true
    }

    private fun destroy() {
        if (destroyed) return
        destroyed = true
        native.destroy()
        onClosed?.invoke(this)
    }
}
