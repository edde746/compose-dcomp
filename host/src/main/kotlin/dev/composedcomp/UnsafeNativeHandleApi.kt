package dev.composedcomp

/**
 * Marks APIs that expose raw native Windows handles (`HWND`, `ID3D12Device*`,
 * `ID3D12CommandQueue*`, `IDXGISwapChain*`, `IDCompositionVisual2*`) for interoperability
 * with external native renderers such as `libmpv`, WebView2, Vulkan, or custom D3D12 engines.
 *
 * Callers must respect COM reference-counting and Win32 thread-affinity rules when using
 * handles obtained through this escape hatch.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Exposes raw Win32/COM/D3D12 native pointer handles. Caller is responsible for lifetime and thread safety.",
)
@Retention(AnnotationRetention.BINARY)
public annotation class UnsafeNativeHandleApi
