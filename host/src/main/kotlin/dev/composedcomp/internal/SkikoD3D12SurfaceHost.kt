package dev.composedcomp.internal

import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.PixelGeometry
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.SurfaceProps
import org.jetbrains.skiko.Library
import java.lang.foreign.MemorySegment

/**
 * Manages the Skiko/Skia Ganesh D3D12 [DirectContext] and per-backbuffer [BackendRenderTarget] + [Surface]
 * wrappers over the native DXGI flip-model composition swapchain owned by `dcomp_host.dll`.
 */
internal class SkikoD3D12SurfaceHost(
    private val native: DcompNative,
    private val windowHandle: MemorySegment,
) : AutoCloseable {

    private var directContext: DirectContext? = null
    private var renderTargets: Array<BackendRenderTarget?> = emptyArray()
    private var surfaces: Array<Surface?> = emptyArray()
    private var bufferCount: Int = 0
    private var dxgiFormat: Int = 87 // DXGI_FORMAT_B8G8R8A8_UNORM
    var widthPx: Int = 0
        private set
    var heightPx: Int = 0
        private set
    var isWarp: Boolean = false
        private set

    init {
        Library.load()
        try {
            createContextAndSurfaces()
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun createContextAndSurfaces() {
        val handles = native.getD3D12Handles(windowHandle)
        val skiaDevicePtr = native.getSkiaDevice(windowHandle)
        check(handles.adapterPtr != 0L && skiaDevicePtr != 0L && handles.commandQueuePtr != 0L) {
            "Invalid native D3D12 handles (adapter=${handles.adapterPtr}, skiaDevice=$skiaDevicePtr, queue=${handles.commandQueuePtr})"
        }

        bufferCount = handles.bufferCount
        dxgiFormat = handles.dxgiFormat
        widthPx = handles.widthPx
        heightPx = handles.heightPx
        isWarp = handles.isWarp

        directContext = DirectContext.makeDirect3D(
            adapterPtr = handles.adapterPtr,
            devicePtr = skiaDevicePtr,
            queuePtr = handles.commandQueuePtr,
        )
        renderTargets = arrayOfNulls(bufferCount)
        surfaces = arrayOfNulls(bufferCount)
        acquireSurfaces(widthPx, heightPx)
    }

    private fun acquireSurfaces(width: Int, height: Int) {
        val ctx = checkNotNull(directContext) { "Skia DirectContext is null" }
        val props = SurfaceProps(pixelGeometry = PixelGeometry.RGB_H)
        try {
            for (i in 0 until bufferCount) {
                val resourcePtr = native.getBackbuffer(windowHandle, i)
                check(resourcePtr != 0L) { "Backbuffer $i resource pointer is null" }
                val rt = BackendRenderTarget.makeDirect3D(
                    width = width,
                    height = height,
                    texturePtr = resourcePtr,
                    format = dxgiFormat,
                    sampleCnt = 1,
                    levelCnt = 1,
                )
                val surface = Surface.makeFromBackendRenderTarget(
                    context = ctx,
                    rt = rt,
                    origin = SurfaceOrigin.TOP_LEFT,
                    colorFormat = SurfaceColorFormat.BGRA_8888,
                    colorSpace = ColorSpace.sRGB,
                    surfaceProps = props,
                ) ?: run {
                    rt.close()
                    error("Surface.makeFromBackendRenderTarget returned null for backbuffer $i (${width}x${height})")
                }
                renderTargets[i] = rt
                surfaces[i] = surface
            }
            widthPx = width
            heightPx = height
        } catch (t: Throwable) {
            for (i in surfaces.indices) {
                surfaces[i]?.close()
                surfaces[i] = null
                renderTargets[i]?.close()
                renderTargets[i] = null
            }
            throw t
        }
    }

    fun releaseSurfacesForResize(syncCpu: Boolean) {
        for (i in surfaces.indices) {
            surfaces[i]?.close()
            surfaces[i] = null
            renderTargets[i]?.close()
            renderTargets[i] = null
        }
        directContext?.let { ctx ->
            ctx.flush()
            ctx.submit(syncCpu = syncCpu)
        }
    }

    fun resize(newWidthPx: Int, newHeightPx: Int): Int {
        val w = newWidthPx.coerceAtLeast(1)
        val h = newHeightPx.coerceAtLeast(1)
        // Must pass syncCpu = true so Skia's GrD3DGpu::checkForFinishedCommandLists() releases
        // its internal ID3D12Resource COM refs to old swapchain backbuffers before ResizeBuffers().
        releaseSurfacesForResize(syncCpu = true)
        val res = native.resizeSwapchain(windowHandle, w, h)
        if (res != DcompAbi.OK) {
            return res
        }
        acquireSurfaces(w, h)
        return DcompAbi.OK
    }

    fun hasValidSurfaces(): Boolean =
        surfaces.isNotEmpty() && surfaces.all { it != null }

    fun surfaceForBackbuffer(index: Int): Surface =
        checkNotNull(surfaces[index]) { "Surface for backbuffer $index is not initialized" }

    fun recreateAfterDeviceLost(preferWarp: Boolean): Int {
        // Abandon context so Skia does not attempt GPU calls on a removed device
        directContext?.abandon()
        for (i in surfaces.indices) {
            surfaces[i]?.close()
            surfaces[i] = null
            renderTargets[i]?.close()
            renderTargets[i] = null
        }
        directContext?.close()
        directContext = null

        val res = native.recreateGraphics(windowHandle, preferWarp)
        if (res != DcompAbi.OK) {
            return res
        }
        createContextAndSurfaces()
        return DcompAbi.OK
    }

    override fun close() {
        releaseSurfacesForResize(syncCpu = true)
        directContext?.close()
        directContext = null
        renderTargets = emptyArray()
        surfaces = emptyArray()
    }
}
