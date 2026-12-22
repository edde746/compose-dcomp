package dev.composedcomp

/**
 * Marks APIs that expose raw native handles (`HWND`, `ID3D12Device*`, `IDXGISwapChain*`, `IDCompositionVisual2*`,
 * `wl_display*`, `wl_surface*`) for interoperability with external renderers such as `libmpv` or custom D3D12 engines.
 *
 * All handles are borrowed. Callers must respect the reference-counting, thread-affinity and commit-ownership rules
 * documented on each of them.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Exposes raw native handles. The caller is responsible for lifetime and thread safety.",
)
@Retention(AnnotationRetention.BINARY)
public annotation class UnsafeNativeHandleApi
