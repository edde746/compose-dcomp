package dev.composedcomp

import dev.composedcomp.internal.DcompAbi
import dev.composedcomp.internal.DcompNative
import dev.composedcomp.internal.WindowNativeGate
import java.lang.foreign.MemorySegment

/**
 * Built-in D3D12/DXGI synthetic underlay producer (separate D3D12 command queue + composition
 * swapchain) for demonstrating and verifying atomic multi-plane compositing without external
 * video decoders.
 */
public class SyntheticUnderlaySurface internal constructor(
    private val native: DcompNative,
    private val gate: WindowNativeGate,
    private val handle: MemorySegment,
    private val onClosed: ((SyntheticUnderlaySurface) -> Unit)? = null,
) : AutoCloseable {

    @Volatile
    private var closed = false
    @Volatile
    private var finalPresentCount = 0L
    private val lock = Any()

    @UnsafeNativeHandleApi
    public val swapChainHandle: Long
        get() = synchronized(lock) { if (closed) 0L else gate.ifLive(0L) { native.synthGetSwapchain(handle) } }

    public val presentCount: Long
        get() = synchronized(lock) {
            if (closed) {
                finalPresentCount
            } else {
                gate.ifLive(finalPresentCount) { native.synthGetPresentCount(handle) }.also { finalPresentCount = it }
            }
        }

    public fun resize(widthPx: Int, heightPx: Int) {
        synchronized(lock) {
            if (closed) return
            val res = gate.ifLive(DcompAbi.OK) { native.synthResize(handle, widthPx.coerceAtLeast(1), heightPx.coerceAtLeast(1)) }
            if (res != DcompAbi.OK && res != DcompAbi.ERR_DEVICE_LOST) {
                error("dcomp_synth_underlay_resize failed: ${DcompAbi.resultName(res)}")
            }
        }
    }

    public fun renderFrame(phaseSeconds: Float): Boolean {
        synchronized(lock) {
            if (closed) return false
            val res = gate.ifLive(DcompAbi.ERR_NOT_FOUND) { native.synthRenderFrame(handle, phaseSeconds) }
            return res == DcompAbi.OK
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            gate.ifLive(Unit) { finalPresentCount = native.synthGetPresentCount(handle) }
            closed = true
            gate.release { native.synthDestroy(handle) }
        }
        onClosed?.invoke(this)
    }
}
