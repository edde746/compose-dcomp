package dev.composedcomp.internal

import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.GLAssembledInterface
import org.jetbrains.skia.PixelGeometry
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.SurfaceProps
import org.jetbrains.skia.makeGLWithInterface
import org.jetbrains.skiko.Library
import java.lang.foreign.MemorySegment

/**
 * Manages the Skiko/Skia Ganesh [DirectContext] and per-backbuffer [BackendRenderTarget] + [Surface]
 * wrappers over the native swapchain owned by `dcomp_host.dll` (Windows D3D12 + DirectComposition)
 * or `libdcomp_host.so` (Linux Wayland + EGL/GLES 3.0).
 */
internal class SkikoD3D12SurfaceHost(
    private val native: DcompNative,
    private val windowHandle: MemorySegment,
) : AutoCloseable {

    val backendType: Int = native.getBackendType(windowHandle)

    private var directContext: DirectContext? = null
    private var glInterface: GLAssembledInterface? = null
    private var renderTargets: Array<BackendRenderTarget?> = emptyArray()
    private var surfaces: Array<Surface?> = emptyArray()
    private var bufferCount: Int = 0

    // D3D12 parameters
    private var dxgiFormat: Int = 87 // DXGI_FORMAT_B8G8R8A8_UNORM

    // Wayland-EGL parameters
    private var glFboId: Int = 0
    private var glFormat: Int = 0x8058 // GL_RGBA8
    private var glStencilBits: Int = 8
    private var glSampleCount: Int = 0

    var widthPx: Int = 0
        private set
    var heightPx: Int = 0
        private set
    var dpiScale: Float = 1f
        private set
    var isWarp: Boolean = false
        private set
    var d3d12DevicePtr: Long = 0L
        private set
    var d3d12CommandQueuePtr: Long = 0L
        private set
    var nativeDisplayPtr: Long = 0L
        private set
    var nativeSurfacePtr: Long = 0L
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
        when (backendType) {
            DcompAbi.BACKEND_D3D12 -> createD3D12ContextAndSurfaces()
            DcompAbi.BACKEND_WL_EGL -> createWaylandGlContextAndSurfaces()
            else -> error("Unsupported native graphics backend type: $backendType")
        }
    }

    private fun createD3D12ContextAndSurfaces() {
        val handles = native.getD3D12Handles(windowHandle)
        val skiaDevicePtr = native.getSkiaDevice(windowHandle)
        check(handles.adapterPtr != 0L && skiaDevicePtr != 0L && handles.commandQueuePtr != 0L) {
            "Invalid native D3D12 handles (adapter=${handles.adapterPtr}, skiaDevice=$skiaDevicePtr, queue=${handles.commandQueuePtr})"
        }

        bufferCount = handles.bufferCount
        dxgiFormat = handles.dxgiFormat
        widthPx = handles.widthPx
        heightPx = handles.heightPx
        dpiScale = handles.dpiScale
        isWarp = handles.isWarp
        d3d12DevicePtr = handles.devicePtr
        d3d12CommandQueuePtr = handles.commandQueuePtr
        nativeDisplayPtr = 0L
        nativeSurfacePtr = 0L

        directContext = DirectContext.makeDirect3D(
            adapterPtr = handles.adapterPtr,
            devicePtr = skiaDevicePtr,
            queuePtr = handles.commandQueuePtr,
        )
        renderTargets = arrayOfNulls(bufferCount)
        surfaces = arrayOfNulls(bufferCount)
        acquireSurfaces(widthPx, heightPx)
    }

    private fun createWaylandGlContextAndSurfaces() {
        val prep = native.prepareBackbuffer(windowHandle, 0)
        check(prep == DcompAbi.OK) {
            "dcomp_window_prepare_backbuffer failed before Skia GL context creation: ${DcompAbi.resultName(prep)}"
        }
        val gl = native.getGLHandles(windowHandle)
        check(gl.getProcFnPtr != 0L && gl.eglContextPtr != 0L) {
            "Invalid native Wayland EGL handles (eglContext=${gl.eglContextPtr}, getProcFn=${gl.getProcFnPtr})"
        }

        bufferCount = 1
        widthPx = gl.widthPx
        heightPx = gl.heightPx
        dpiScale = gl.dpiScale
        isWarp = gl.isSoftware
        glFboId = gl.fboId
        glFormat = gl.glFormat
        glStencilBits = gl.stencilBits
        glSampleCount = gl.sampleCount
        d3d12DevicePtr = 0L
        d3d12CommandQueuePtr = 0L
        nativeDisplayPtr = gl.wlDisplayPtr
        nativeSurfacePtr = gl.wlSurfacePtr

        val iface = GLAssembledInterface.createFromNativePointers(gl.getProcCtxPtr, gl.getProcFnPtr)
        glInterface = iface
        directContext = DirectContext.makeGLWithInterface(iface)
        renderTargets = arrayOfNulls(1)
        surfaces = arrayOfNulls(1)
        acquireSurfaces(widthPx, heightPx)
    }

    private fun acquireSurfaces(width: Int, height: Int) {
        val ctx = checkNotNull(directContext) { "Skia DirectContext is null" }
        val props = SurfaceProps(pixelGeometry = PixelGeometry.RGB_H)
        try {
            if (backendType == DcompAbi.BACKEND_D3D12) {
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
                        error("Surface.makeFromBackendRenderTarget returned null for D3D12 backbuffer $i (${width}x${height})")
                    }
                    renderTargets[i] = rt
                    surfaces[i] = surface
                }
            } else {
                val rt = BackendRenderTarget.makeGL(
                    width = width,
                    height = height,
                    sampleCnt = glSampleCount,
                    stencilBits = glStencilBits,
                    fbId = glFboId,
                    fbFormat = glFormat,
                )
                val surface = Surface.makeFromBackendRenderTarget(
                    context = ctx,
                    rt = rt,
                    origin = SurfaceOrigin.BOTTOM_LEFT,
                    colorFormat = SurfaceColorFormat.RGBA_8888,
                    colorSpace = ColorSpace.sRGB,
                    surfaceProps = props,
                ) ?: run {
                    rt.close()
                    error("Surface.makeFromBackendRenderTarget returned null for Wayland EGL FBO $glFboId (${width}x${height})")
                }
                renderTargets[0] = rt
                surfaces[0] = surface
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
        if (backendType == DcompAbi.BACKEND_WL_EGL) {
            native.prepareBackbuffer(windowHandle, 0)
        }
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
        // On D3D12, syncCpu = true is required so Skia's GrD3DGpu::checkForFinishedCommandLists()
        // releases its internal ID3D12Resource COM refs to old swapchain backbuffers before ResizeBuffers().
        releaseSurfacesForResize(syncCpu = backendType == DcompAbi.BACKEND_D3D12)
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
        // Abandon context so Skia does not attempt GPU calls on a removed device / lost EGL context
        directContext?.abandon()
        for (i in surfaces.indices) {
            surfaces[i]?.close()
            surfaces[i] = null
            renderTargets[i]?.close()
            renderTargets[i] = null
        }
        directContext?.close()
        directContext = null
        glInterface?.close()
        glInterface = null

        val res = native.recreateGraphics(windowHandle, preferWarp)
        if (res != DcompAbi.OK) {
            return res
        }
        createContextAndSurfaces()
        return DcompAbi.OK
    }

    override fun close() {
        releaseSurfacesForResize(syncCpu = backendType == DcompAbi.BACKEND_D3D12)
        directContext?.close()
        directContext = null
        glInterface?.close()
        glInterface = null
        renderTargets = emptyArray()
        surfaces = emptyArray()
    }
}
