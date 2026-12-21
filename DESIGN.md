# `compose-dcomp` Architecture & Phase 0 Feasibility Design

> **Verified against resolved Windows x64 artifacts on JDK 25.0.4 (Windows 11 26300, RTX 4090 + `d3d12SDKLayers.dll`):**
> - Kotlin `2.4.21` (`kotlin-stdlib:2.4.21`)
> - Compose Multiplatform `1.13.0` (`ui-desktop:1.13.0`, `ui-skiko-desktop:1.13.0`, `ui-graphics-desktop:1.13.0`, `ui-text-desktop:1.13.0`, `foundation-desktop:1.13.0`, `androidx.compose.runtime:runtime-desktop:1.13.0`)
> - Skiko `0.156.1` (`skiko-awt:0.156.1`, `skiko-awt-runtime-windows-x64:0.156.1` / `skiko-windows-x64.dll`)
> - `kotlinx-coroutines-core:1.11.0`

---

## 1. Skiko D3D12 Surface Seam

### 1.1 Verified Public APIs & Native Exports (`skiko-awt:0.156.1` / `skiko-windows-x64.dll`)

Inspection of `skiko-awt-0.156.1.jar` (`javap -p -c`) and `skiko-windows-x64.dll` (`dumpbin /EXPORTS`, `/IMPORTS`, `/DISASM`) confirms that **all required D3D12 integration entry points are already public JVM APIs in `org.jetbrains.skia.*`** and **zero classes in `org.jetbrains.skia.*` reference `java.awt.*` or `javax.swing.*`**:

| Layer | Verified JVM Symbol | Exported Native Symbol in `skiko-windows-x64.dll` |
|---|---|---|
| Native loader | `org.jetbrains.skiko.Library.load()` | Extracts/loads `skiko-windows-x64.dll` + `icudtl.dat`; `Setup.init` skips LAF unless `skiko.rendering.laf.global == "true"` (**0 AWT classes loaded**) |
| Skia D3D12 context | `org.jetbrains.skia.DirectContext.Companion.makeDirect3D(adapterPtr: Long, devicePtr: Long, queuePtr: Long): DirectContext` | `Java_org_jetbrains_skia_DirectContextKt__1nMakeDirect3D` |
| Backbuffer render target | `org.jetbrains.skia.BackendRenderTarget.Companion.makeDirect3D(width: Int, height: Int, texturePtr: Long, format: Int, sampleCnt: Int, levelCnt: Int): BackendRenderTarget` | `Java_org_jetbrains_skia_BackendRenderTargetKt__1nMakeDirect3D` |
| Surface wrapper | `org.jetbrains.skia.Surface.Companion.makeFromBackendRenderTarget(context, renderTarget, SurfaceOrigin.TOP_LEFT, SurfaceColorFormat.BGRA_8888, ColorSpace.sRGB, surfaceProps): Surface?` | `Java_org_jetbrains_skia_SurfaceKt__1nMakeFromBackendRenderTarget` |
| GPU flush & submit | `org.jetbrains.skia.Surface.flushAndSubmit(syncCpu: Boolean)` / `DirectContext.flush()` / `DirectContext.submit(syncCpu: Boolean)` | `Java_org_jetbrains_skia_DirectContextKt__1nFlushAndSubmit`, `DirectContext_nFlushDefault`, `_nSubmit` |
| Context abandon (device lost) | `org.jetbrains.skia.DirectContext.abandon()` | `Java_org_jetbrains_skia_DirectContextKt__1nAbandon` |

`skiko-windows-x64.dll` static import table contains only `ADVAPI32.dll`, `GDI32.dll`, `dwmapi.dll`, `ole32.dll`, `PROPSYS.dll`, `USER32.dll`, `WINMM.dll`, `KERNEL32.dll` — **no static dependency on `jawt.dll` or `awt.dll`**.

### 1.2 Disassembly-Verified COM Refcounting & Resource State Contract

Disassembly of `skiko-windows-x64.dll` verified the exact ownership and state semantics:

1. **`_nMakeDirect3D` (`DirectContext`):**
   - Calls `IUnknown::AddRef()` on `adapterPtr` (`IDXGIAdapter1*`), `devicePtr` (`ID3D12Device*`), and `queuePtr` (`ID3D12CommandQueue*`), constructing a `GrD3DBackendContext`, calling `GrDirectContext::MakeDirect3D`, and releasing its local stack `gr_cp`s.
   - Calling `directContext.close()` releases Skia's references cleanly.
2. **`_nMakeDirect3D` (`BackendRenderTarget`):**
   - Calls `IUnknown::AddRef()` on `texturePtr` (`ID3D12Resource*`), initializes `GrD3DTextureResourceInfo::fResourceState = 0` (`D3D12_RESOURCE_STATE_COMMON` == `D3D12_RESOURCE_STATE_PRESENT`), sets `fFormat = format` (`87` for `DXGI_FORMAT_B8G8R8A8_UNORM`, matching `org.jetbrains.skiko.graphicapi.DxgiFormat.B8G8R8A8_UNORM`), `fSampleCount = 1`, `fLevelCount = 1`.
   - Releases its `ID3D12Resource*` reference when `BackendRenderTarget.close()` and `Surface.close()` complete.
3. **Flush, Barriers & Present transitions:**
   - Empirical Windows 11 D3D12 Debug Layer verification showed `Surface.flushAndSubmit(syncCpu = false)` leaves wrapped backbuffers in `D3D12_RESOURCE_STATE_RENDER_TARGET` (while updating Skia's internal tracked state to `RENDER_TARGET`) rather than transitioning back to `PRESENT`.
   - `dcomp_window_present_and_commit` therefore submits an explicit `RENDER_TARGET -> PRESENT` barrier before `IDXGISwapChain3::Present()`, and `dcomp_window_prepare_backbuffer` tracks a 3-state machine (`FreshCommon`, `PreparedRT`, `PresentedSkiaCachedRT`) to wait on the per-backbuffer fence and submit `PRESENT -> RENDER_TARGET` on reuse.
   - `compose-dcomp` passes `syncCpu = false` on normal frames and relies on per-backbuffer `ID3D12Fence` values plus DXGI's `GetFrameLatencyWaitableObject()` for pipelined, zero-stall flip-model pacing.
4. **Strict Resize & Teardown Sequence (Zero Live Object Leaks):**
   ```
   1. Close all per-backbuffer org.jetbrains.skia.Surface objects
   2. Close all per-backbuffer org.jetbrains.skia.BackendRenderTarget objects
   3. directContext.flush(); directContext.submit(syncCpu = false on resize, true on close)
   4. Native GPU fence drain: queue->Signal(fence, ++v); WaitForSingleObject(fenceEvent, INFINITE)
   5. Native release of ComPtr<ID3D12Resource> backbuffers[]
   6. swapChain->ResizeBuffers(...)  (or release swapchain -> directContext.close() -> D3D12 device teardown)
   7. Reacquire swapchain backbuffers -> recreate BackendRenderTarget + Surface per buffer
   ```
   On `DXGI_ERROR_DEVICE_REMOVED` / `DXGI_ERROR_DEVICE_RESET`: invoke `onBeforeRelease` listeners (detaching/closing device-dependent swapchains), call `directContext.abandon()`, close surfaces/targets/context, tear down native D3D12/DXGI/DComp resources, recreate the full graphics stack against the current adapter (falling back to WARP if repeated hardware TDR occurs), and invoke `onAfterRecreate` listeners.

### 1.3 Option Comparison & Selection

| Option | Assessment | Decision |
|---|---|---|
| **(a) Official public Skiko `org.jetbrains.skia.*` APIs** (`DirectContext.makeDirect3D`, `BackendRenderTarget.makeDirect3D`, `Surface.makeFromBackendRenderTarget`) + thin COM `ID3D12Device` proxy in `dcomp_host.dll` | Zero custom JNI, zero Skia headers/compilation, clean COM refcount semantics, zero AWT dependency, fixes Skiko `0.156.1` PSO quality & heap bugs cleanly at the root. | **Selected** |
| **(b) Custom native Skia/Skiko JNI bridge** | Unnecessary: would require matching exact Skia C++ ABI/headers from Skiko's build, creating tight binary fragility with zero functional benefit over (a). | Rejected |
| **(c) Patchable Skiko fork** | High maintenance burden, breaks standard Maven Central consumption. | Rejected |

**Version coupling note:** Coupling to Skiko `0.156.1` / CMP `1.13.0` spans: (1) public Skiko D3D12 APIs (`DirectContext.makeDirect3D`, `BackendRenderTarget.makeDirect3D`, `Surface.makeFromBackendRenderTarget`, `Surface.flushAndSubmit`, `Library.load`), (2) the thin `SkiaD3D12DeviceProxy` COM wrapper (Section 5) and external `PRESENT <-> RENDER_TARGET` barrier state machine, and (3) the 9 binary-compatible classpath shims + `Win32MainDispatcherFactory` + `registerSkikoComposeImplementation()` / `FrameRecomposer` / `CanvasLayersComposeScene` in CMP `1.13.0`.

---

## 2. Compose Non-EDT Scene Contract (`CMP 1.13.0`)

### 2.1 Verified CMP `1.13.0` Scene & Runtime APIs

Inspection of `ui-desktop-1.13.0.jar` and `ui-skiko-desktop-1.13.0.jar` revealed several CMP `1.13.0`-specific contracts:

1. **Mandatory Skiko backend registration:**
   - CMP `1.13.0` moved Skia graphics/text registration into `ui-skiko-desktop-1.13.0.jar`.
   - Before creating `FontFamily.Resolver` or `CanvasLayersComposeScene`, the host **must** invoke `androidx.compose.ui.platform.registerSkikoComposeImplementation()`, which registers `SkikoGraphics`, `SkikoText`, and `SkikoGraphicsCompat` (zero AWT).
2. **`FrameRecomposer` (`androidx.compose.ui.platform.FrameRecomposer`):**
   - Constructor: `FrameRecomposer(coroutineContext: CoroutineContext, invalidate: () -> Unit)`.
   - Requires a `ContinuationInterceptor` (`Win32UiDispatcher`) in `coroutineContext`.
   - Internally owns two `FlushCoroutineDispatcher` instances (`trampolineDispatcher` and `frameDispatcher`), a `BroadcastFrameClock`, a `Recomposer`, and registers `GlobalSnapshotManager.register(trampolineDispatcher)`.
   - `performFrame(nanoTime: Long)` flushes `trampolineDispatcher` + `frameDispatcher` and drives `frameClock.sendFrame(nanoTime)`.
   - `hasPendingWork(): Boolean` reports whether recomposition, queued tasks, or animation frame awaiters remain.
3. **`CanvasLayersComposeScene` (`androidx.compose.ui.scene.CanvasLayersComposeScene_skikoKt`):**
   - Factory: `CanvasLayersComposeScene(frameRecomposer, density, layoutDirection, size, platformContext, invalidateLayout, invalidateDraw)`.
   - Drives layout/draw via `measureAndLayout()`, `draw(canvas: androidx.compose.ui.graphics.Canvas)` (`skiaCanvas.asComposeCanvas()`), `hasPendingMeasureOrLayout`, `hasPendingDraw`.
   - Drives input via `sendPointerEvent(...)`, `sendKeyEvent(KeyEvent(...))`, `cancelPointerInput()`.
4. **`PlatformContext` (`androidx.compose.ui.platform.PlatformContext`):**
   - Clean non-AWT interface allowing us to supply:
     - `windowInfo`: custom `WindowInfo` (tracks `isWindowFocused`, `containerSize`, `containerDpSize`, `keyboardModifiers` via Compose `mutableStateOf`) — note `WindowInfoImpl` is `internal`.
     - `taskDispatchers`: `Dispatchers.Default` / `Dispatchers.IO`.
     - `inputModeManager`: custom `InputModeManager` (switches between `Keyboard` and `Touch`).
     - `clipboard`: custom Win32 UTF-16 `Clipboard` (`OpenClipboard` / `CF_UNICODETEXT`).
     - `uriHandler`: custom Win32 `UriHandler` (`ShellExecuteW`).
     - `fontFamilyResolver`: `createFontFamilyResolver()` (Skiko-backed after `registerSkikoComposeImplementation()`).
     - `setPointerIcon(icon)`: maps to Win32 `LoadCursorW` + `SetCursor`.
     - `outOfFrameExecutor`: custom `PlatformOutOfFrameExecutor` (note `AbstractPlatformOutOfFrameExecutor` is `internal`) posting onto `Win32UiDispatcher` and draining before each frame — completely replacing `DesktopPlatformOutOfFrameExecutor` (which uses `java.awt.EventQueue`).
     - `isWindowTransparent = true`: enables premultiplied-alpha compositing over underlay planes.

### 2.2 Empirical Zero-AWT Audit (`-verbose:class` on JDK 25)

Static constant-pool scans (`java.lang.classfile`) + empirical `-verbose:class` runs of `CanvasLayersComposeScene` against CMP `1.13.0` on JDK 25 exposed **all residual AWT/Swing references** on the active Compose Desktop execution path:

| # | Residual CMP `1.13.0` Class | Trigger | AWT/Swing Classes Loaded Without Mitigation | Mitigation in `compose-noawt-shims` |
|---|---|---|---|---|
| 1 | `androidx.compose.ui.Actuals_desktopKt` | **Unconditional on first layout:** `RootNodeOwner$OwnerImpl` creates `RectManager` with default `ExecuteDelayUsingPostAndRemove` -> `Actuals_skikoKt.postDelayed` -> `Actuals_desktopKt.getPostDelayedDispatcher()` -> `MainUIDispatcher_awtKt` -> `SwingDispatcher` (**CMP-10678**) | **63+ classes:** `javax.swing.SwingUtilities`, `javax.swing.Timer`, `java.awt.EventQueue`, `java.awt.Toolkit`, `GraphicsEnvironment`, `sun.java2d.*`, starts AWT EDT and races with Win32 UI thread! | `Actuals_desktopKt.getPostDelayedDispatcher()` returns our pluggable `Win32UiDispatcher` (`Delay` backed by Win32 UI thread timer queue). **Eliminates both AWT boot and `CMP-10678` thread race.** |
| 2 | `androidx.compose.ui.platform.PlatformClipboard_desktopKt` | **Unconditional in `RootNodeOwner$OwnerImpl.<init>`:** calls deprecated `createPlatformClipboardManager()` even when `PlatformContext.clipboard` is overridden | `java.awt.HeadlessException`, `java.awt.datatransfer.Clipboard`, `java.awt.datatransfer.UnsupportedFlavorException` | Binary-compatible `PlatformClipboard_desktopKt` returning Win32 `ClipboardManager` / `Clipboard` with zero `java.awt.*` references. |
| 3 | `androidx.compose.ui.input.pointer.PointerIcon_desktopKt` | First reference to `PointerIcon.Default` / `Hand` / `Text` / `Crosshair` (e.g. `BasicTextField`, `Modifier.pointerHoverIcon`, `RootNodeOwner$PointerIconServiceImpl`) | `java.awt.Cursor`, `sun.awt.AWTAccessor$CursorAccessor` | Binary-compatible `PointerIcon_desktopKt` returning lightweight zero-AWT `Win32PointerIcon` tokens mapped directly to Win32 `IDC_*` cursors. |
| 4 | `androidx.compose.foundation.gestures.DesktopScrollable_desktopKt` | Mouse wheel scrolling in `LazyColumn` / `verticalScroll` (`LocalScrollConfig` is `internal` and defaults to `WindowsWinUIConfig`, which calls `AwtEvents_desktopKt.getAwtEventOrNull` + `instanceof MouseWheelEvent`) | `java.awt.event.MouseEvent`, `java.awt.event.MouseWheelEvent` | Binary-compatible `DesktopScrollable_desktopKt` computing scroll deltas directly from `PointerEvent.changes` (`scrollDelta`) + Win32 `SPI_GETWHEELSCROLLLINES`. |
| 5 | `androidx.compose.foundation.text.TextFieldKeyInput_desktopKt` + `androidx.compose.foundation.internal.ClipboardUtils_desktopKt` + `ClipboardPasteState` | Typing or copy/paste in `BasicTextField` (`isTypedEvent` checks `AwtEvent.KEY_TYPED`; `ClipboardUtils` casts `ClipEntry` to `java.awt.datatransfer.Transferable`) | `java.awt.event.KeyEvent`, `java.awt.datatransfer.*` | Binary-compatible shims: `isTypedEvent` checks `InternalKeyEvent.codePoint` (from Win32 `WM_CHAR`); `ClipboardUtils` reads/writes plain UTF-16 text via `ClipEntry` string payload. |
| 6 | `org.jetbrains.skiko.MainUIDispatcher_awtKt` + `androidx.compose.ui.text.intl.DesktopPlatformLocale_desktopKt` | Any caller touching `MainUIDispatcher` or `Locale.isRtl` | `org.jetbrains.skiko.SwingDispatcher`, `java.awt.ComponentOrientation` | Binary-compatible shims delegating `MainUIDispatcher` to `Win32UiDispatcher` and `isRtl` to BCP-47 / Unicode directionality. |

**Architecture of `compose-noawt-shims`:**
- Lives in a small, self-contained Gradle module (`shims/`) ordered ahead of `ui-desktop`/`foundation-desktop` on the runtime classpath (no JVM `-javaagent`, no `--add-opens`, no forked Maven artifacts, fully compatible with JDK 25 AOT Cache / JEP 483/514/515).
- Each shim preserves exact JVM binary signatures verified against `javap` of CMP `1.13.0` and delegates behavior via an internal service holder in `host/` (`Win32RuntimeHooks`).
- Harness verification asserts **zero `java.awt.*` / `javax.swing.*` classes loaded** both under `-verbose:class` on a full JDK AND via `--limit-modules` excluding `java.desktop` & `java.datatransfer` where applicable.

### 2.3 Single-Threaded Win32 UI Threading & Exception Contract

Every Win32, DirectComposition, D3D12/Skiko, and Compose UI operation executes strictly on **one dedicated Win32 UI thread** (running on the invoking thread of `runDirectCompositionWindow {}`; one active window per JVM process):

1. **Win32 Message Loop + Coroutine Dispatcher (`Win32UiDispatcher`):**
   - Implements `CoroutineDispatcher` and `Delay`.
   - Immediate tasks (`dispatch`) enqueue onto a lock-free `ConcurrentLinkedQueue<Runnable>` and wake the Win32 loop with `PostMessageW(hwnd, WM_APP_DISPATCH, 0, 0)` (coalesced via an `AtomicBoolean` wakeup flag to avoid flooding the Win32 10,000-message queue limit).
   - Delayed tasks (`scheduleResumeAfterDelay` / `invokeOnTimeout`) insert into a thread-safe min-heap keyed by `System.nanoTime()` deadline and arm/wake the loop's `MsgWaitForMultipleObjectsEx` timeout (no `javax.swing.Timer`, no extra timer threads needed).
   - `GlobalSnapshotManager` registers on `FrameRecomposer`'s `trampolineDispatcher` -> dispatches through `Win32UiDispatcher` -> `Snapshot.sendApplyNotifications()` runs strictly on the Win32 UI thread (zero races with background snapshot mutations).
   - `RectManager` delayed callbacks (`Actuals_desktopKt.postDelayed`) dispatch through `Win32UiDispatcher` -> run strictly on the Win32 UI thread (zero `CMP-10678` races).
2. **On-Demand Frame Pacing & Idle Behavior:**
   - Invalidation flags (`dirtyRecompose`, `dirtyLayout`, `dirtyDraw`, `dirtyVisuals`) are set by `FrameRecomposer`'s `invalidate`, `CanvasLayersComposeScene`'s `invalidateLayout`/`invalidateDraw`, input events, resize events, or underlay bounds changes.
   - When all dirty flags are clear and `!frameRecomposer.hasPendingWork()` and `!scene.hasPendingMeasureOrLayout` and `!scene.hasPendingDraw`, the Win32 loop sleeps in `MsgWaitForMultipleObjectsEx` on Win32 messages + wakeup event -> **0% CPU and 0 Compose presents/sec**, even while an external underlay swapchain presents at 60fps on its own producer thread.
   - When dirty, the loop waits (non-stalling via `MsgWaitForMultipleObjectsEx` on the DXGI `frameLatencyWaitableObject` + message mask `QS_ALLINPUT`, or immediately during synchronous modal resize) so frames pace cleanly at the monitor's refresh rate without blocking input delivery.
3. **Uncaught Exception Handling (`DirectCompositionExceptionHandler`):**
   - Installed both as a `CoroutineExceptionHandler` in `FrameRecomposer`'s `CoroutineContext` AND wrapping every frame tick (`performFrame`, `measureAndLayout`, `draw`), input dispatch, and `outOfFrameExecutor.drain()`.
   - Exceptions invoke the user-configured handler (default: logs the stack trace to `stderr` while keeping the render loop alive so user code errors never silently wedge the Win32 loop or leak D3D12/COM objects).

---

## 3. DirectComposition Visual Tree & External Plane Contract

### 3.1 Visual Tree Topology & Atomic Commit

```
HWND (WS_EX_NOREDIRECTIONBITMAP, Per-Monitor DPI Awareness v2)
 └── IDCompositionTarget (topmost = TRUE)
      └── rootVisual (IDCompositionVisual2)
           ├── underlayRootVisual (IDCompositionVisual2)   [Z-order: behind Compose]
           │    └── planeVisual[k] (IDCompositionVisual2)
           │         • SetOffsetX / SetOffsetY (physical px)
           │         • SetClip(D2D_RECT_F) (physical px, clipped to window & ancestor)
           │         • SetContent(IUnknown* externalSwapChain or child IDCompositionVisual)
           ├── composeVisual (IDCompositionVisual2)        [Z-order: Compose UI]
           │    • SetContent(composeSwapChain: B8G8R8A8_UNORM, FLIP_DISCARD, PREMULTIPLIED)
           └── overlayRootVisual (IDCompositionVisual2)    [Z-order: above Compose]
                └── planeVisual[m] (IDCompositionVisual2)
```

**Atomic Frame Commit Protocol:**
1. During `scene.measureAndLayout()`, `NativeUnderlayPlane` / `NativeOverlayPlane` composables report their window-space layout rect & clip rect (in physical pixels) into a pending plane-update list on the UI thread via `dcomp_plane_set_bounds(...)` (which mutates DirectComposition visual properties in the DComp batch **without** calling `Commit()`).
2. `scene.draw(canvas)` clears the Compose backbuffer to `Color.Transparent` (`0x00000000` premultiplied) and draws Compose UI (translucent OSD controls, rounded cutouts, text, gradients) directly into the Compose backbuffer.
3. `surface.flushAndSubmit(syncCpu = false)` submits Skia's D3D12 command lists.
4. `dcomp_window_present_and_commit(...)` executes `composeSwapChain->Present(syncInterval, presentFlags)`, signals the per-backbuffer `ID3D12Fence`, and calls **`IDCompositionDevice::Commit()`** ONCE.
5. If a plane's bounds changed without Compose needing a pixel redraw, `dcomp_window_commit_visuals(...)` still calls `IDCompositionDevice::Commit()` at the end of the layout tick.
6. DWM latches the new Compose backbuffer **and** the updated underlay/overlay visual transforms/clips in the **exact same compositor frame**.
7. **Synchronous Modal Resize (`WM_ENTERSIZEMOVE` / `WM_SIZE` / `WM_DPICHANGED`):**
   - While Win32 runs its modal resize loop inside `DefWindowProcW`, our `WndProc` intercepts `WM_SIZE` (and `WM_DPICHANGED` with the suggested `RECT*`), invokes a registered FFM upcall (`on_sync_resize(widthPx, heightPx, dpiScale)`), which synchronously executes:
     1. Release Skiko surfaces/targets + `directContext.flush(); submit(false)` + native GPU fence drain + `swapChain->ResizeBuffers(...)` + recreate Skiko surfaces/targets.
     2. Update `scene.size` & `scene.density`, run `performFrame` + `measureAndLayout` (updating all underlay plane bounds!) + `draw`.
     3. `surface.flushAndSubmit(false)` + `Present(0, 0)` + `IDCompositionDevice::Commit()`.
   - Because `WS_EX_NOREDIRECTIONBITMAP` eliminates the GDI redirection surface entirely and every `WM_SIZE` commits a freshly rendered backbuffer + matching underlay bounds atomically before returning, there are **zero white/blank frames** and **zero stretched frames** during drag-resize.

### 3.2 Versioned Flat C ABI (`native/include/dcomp_host.h`)

The authoritative C ABI contract lives in `native/include/dcomp_host.h` (verified at compile time with `static_assert`s on `sizeof`, `alignof`, and `offsetof` in `dcomp_graphics.cpp`). Key invariants:
- `DCOMP_HOST_ABI_VERSION = 5u`, checked on `dcomp_global_init` and `DcompNative.load()`.
- Four flat, zero-padding ABI structs: `DcompEvent` (64B, 8-byte aligned), `DcompWindowConfig` (56B), `DcompD3D12Handles` (56B), `DcompWindowPlacement` (24B).
- `dcomp_window_get_d3d12_handles` exposes raw unwrapped `ID3D12Device*` / `IDXGIAdapter1*` / `ID3D12CommandQueue*` for external renderers; `dcomp_window_get_skia_device` exposes the thin `SkiaD3D12DeviceProxy` exclusively for Skiko's `DirectContext.makeDirect3D`.
- Debug/hygiene introspection: `dcomp_window_is_debug_layer_active`, `dcomp_is_dxgi_debug_available`, `dcomp_get_debug_error_count`, `dcomp_report_live_objects`.
- Visual planes: `dcomp_plane_create/destroy`, `dcomp_plane_set_content_swapchain`, `dcomp_plane_set_content_visual`, `dcomp_plane_set_bounds`, `dcomp_plane_set_visible`, `dcomp_plane_get_native_visual`.
- Synthetic underlay & capture helpers: `dcomp_synth_underlay_*` and `dcomp_capture_hwnd_client_bgra`.

### 3.3 Public Kotlin API (`host/`, `explicitApi()`)

All public APIs live in `dev.composedcomp` with zero Win32/COM/AWT types in public signatures; native pointers are strictly isolated behind `@UnsafeNativeHandleApi` (`RequiresOptIn.Level.ERROR`):
- `runDirectCompositionWindow(state, config, exceptionHandler, recordFrameTimestamps, onFramePresented, onCloseRequest, onReady, content): DirectCompositionRunResult`
- `onCloseRequest(DirectCompositionCloseReason)`: `User`, `WindowLost` (the display connection is gone) or `Failure(cause)` (the host failed while running); the UI thread keeps running until `state.close()`, then the window is torn down. Failures while opening are thrown. Windows' `WM_ENDSESSION` ends the JVM as `SIGTERM` does (as AWT), with the UI thread kept running; an app's own `TERM` handler must end the JVM. Native work for the window runs on the UI thread (other threads' calls, such as the clipboard or `getClientRectScreenPx`, are run there and get a fallback once the window ends), so "lost or failed" is one UI-thread flag that skips draws, commits, window requests and events; resources are still destroyed. When that work stops (however the window ends), callers waiting on the UI thread get their fallback at once, and synthetic underlay producers finish their frame in flight and stop, before the app's disposal or any plane deletion. Exceptions: the window's wake (serialized with its destruction) and synthetic underlay frames (each surface under its own lock; resize and destruction run on the UI thread).
- `DirectCompositionWindowState` (snapshot-observable discrete properties + `@Volatile` non-snapshot `telemetry` / `composePresentCount`)
- `DirectCompositionWindowScope` (`createPlane`, `createSyntheticUnderlay`, `recreateGraphics`, `addGraphicsLifecycleListener`, `getClipboardText`/`setClipboardText`, `getClientRectScreenPx`, `runOnUiThread`, plus `@UnsafeNativeHandleApi` `hwnd`/`d3d12DeviceHandle`/`d3d12CommandQueueHandle`)
- `CompositionPlane` / `CompositionPlaneLayer` / `NativeUnderlayPlane(plane, modifier, punchTransparentHole, onBoundsPxChanged)`
- `Win32PointerIcons` (zero-AWT cursor tokens for all 11 Win32 `IDC_*` cursors)

**Atomic hole-punch + bounds contract for `NativeUnderlayPlane`:**
- Uses `Modifier.onGloballyPositioned` to compute unclipped placement bounds (`positionInWindow()` + `size`) and visible clip bounds (`boundsInWindow()`), calling `plane.setBounds(boundsPx = fullBounds, clipPx = clipBounds)` during Compose layout (deduplicating `onBoundsPxChanged`).
- When `punchTransparentHole = true`, draws a `BlendMode.Clear` rectangle over its layout bounds in Compose so opaque Compose ancestors do not occlude the hardware underlay, while Compose siblings drawn *after* `NativeUnderlayPlane` alpha-blend crisply over it via `DXGI_ALPHA_MODE_PREMULTIPLIED`.
- At the end of the same frame, `dcomp_window_present_and_commit` executes `Present()` + `IDCompositionDevice::Commit()` atomically.

---

## 4. Repository Layout & Verification Plan

```
compose-dcomp/
├── DESIGN.md               # This document
├── README.md               # Build, run, consumer classpath, and usage guide
├── LICENSE                 # Apache License 2.0
├── settings.gradle.kts     # Root Gradle 9.8 / JDK 25 / Kotlin 2.4.21 / CMP 1.13.0
├── build.gradle.kts
├── native/                 # CMake + C++20 DLL (dcomp_host.dll), zero external deps
├── shims/                  # 9 minimal zero-AWT CMP 1.13.0 shims + Win32MainDispatcherFactory
├── host/                   # Kotlin JVM library (explicitApi(), FFM bindings, Compose host, unit tests)
├── sample/                 # Interactive demo (translucent Compose OSD over 60fps synthetic underlay)
├── harness/                # Automated Windows verification suite (m1/m2/m3/all)
└── scripts/                # Parameterized PowerShell build & interactive Session 1 runners
```

### Verification Targets
- **Primary GPU + D3D12 Debug Layer host (`pc`):** Windows 11 26300 x64, RTX 4090 (360Hz), JDK 25.0.4, VS 2022, SDK `10.0.26100.0`, `d3d12SDKLayers.dll` + `DXGIDebug.dll`.
- **WARP fallback verification:** Tested via `preferWarp = true` (`Microsoft Basic Render Driver`) with full D3D12 Debug Layer and live-object leak checking.

---

## 5. Verified Implementation Findings (Skiko `0.156.1` + CMP `1.13.0`)

Real execution under the Windows 11 D3D12 Debug Layer (`d3d12SDKLayers.dll`) and `DXGIDebug.dll` surfaced three upstream Skiko/Skia Ganesh D3D12 issues that `dcomp_host.dll` fixes cleanly at the root with **zero `ID3D12InfoQueue` suppressions**:

1. **Swapchain backbuffer resource-state synchronization (`id=538`):**
   - `Surface.flushAndSubmit(syncCpu = false)` leaves the wrapped backbuffer in `D3D12_RESOURCE_STATE_RENDER_TARGET` while updating Skia's internal tracked state to `RENDER_TARGET`.
   - `dcomp_window_present_and_commit` submits an explicit `RENDER_TARGET -> PRESENT` transition before `IDXGISwapChain3::Present()`, and `dcomp_window_prepare_backbuffer` waits on the per-backbuffer GPU fence and transitions `PRESENT -> RENDER_TARGET` on subsequent reuses so Skia's tracked state always matches the true GPU state.
2. **Skiko `BackendRenderTarget.makeDirect3D` `SampleDesc.Quality` bug (`id=614`):**
   - `skiko-windows-x64.dll` leaves `GrD3DTextureResourceInfo::fSampleQualityPattern = DXGI_STANDARD_MULTISAMPLE_QUALITY_PATTERN (0xFFFFFFFF)` even when `sampleCnt == 1`, causing Skia to create invalid PSOs (`count=1, quality=-1`).
   - `native/src/dcomp_skia_device_proxy.cpp` provides a thin COM `ID3D12Device` proxy (`dcomp_window_get_skia_device`, passed exclusively to `DirectContext.makeDirect3D`) that normalizes `SampleDesc.Quality = 0` when `SampleDesc.Count <= 1` in `CreateGraphicsPipelineState`. External renderers reading `dcomp_window_get_d3d12_handles` still receive the raw unwrapped `ID3D12Device*`.
3. **Skia Ganesh non-shader-visible descriptor heap query (`id=1315`):**
   - Upstream Skia calls `GetGPUDescriptorHandleForHeapStart()` unconditionally in `GrD3DDescriptorHeap::Make()` even on non-shader-visible RTV/DSV heaps.
   - `SkiaD3D12DeviceProxy::CreateDescriptorHeap` wraps non-shader-visible `ID3D12DescriptorHeap` instances (which are never passed to `SetDescriptorHeaps`) with `NonShaderVisibleDescriptorHeapProxy`, returning `{0}` from `GetGPUDescriptorHandleForHeapStart()`.
4. **Zero-AWT classpath shims (`shims/`):**
   - 9 minimal shims (loaded ahead of `ui-desktop` and `foundation-desktop`) redirect `Actuals_desktopKt.getPostDelayedDispatcher()` (fixing `CMP-10678`), `MainUIDispatcher_awtKt`, `PlatformClipboard_desktopKt`, `PointerIcon_desktopKt`, `DesktopPlatformLocale_desktopKt`, `DesktopScrollable_desktopKt`, `TextFieldKeyInput_desktopKt`, `ClipboardUtils_desktopKt`, and `ClipboardPasteState`.
   - Verified both via `-Xlog:class+load` (**0 `java.awt.*` / `javax.swing.*` classes loaded**) and via `--limit-modules java.base,java.logging,jdk.unsupported` (running with `java.desktop` and `java.datatransfer` completely excluded from the JVM).
5. **Non-invalidating telemetry (`DirectCompositionWindowState`):**
   - Per-frame counters (`telemetry`, `composePresentCount`) are stored as `@Volatile` non-snapshot fields so inspecting telemetry never triggers self-invalidating Compose recompositions; discrete properties (`sizePx`, `dpiScale`, `adapterName`, `isWarpAdapter`, `syncResizeCount`, `placementMode`, `isFocused`) remain snapshot-observable.
6. **Startup optimization (`dcomp_prewarm_d3d12_async` + lazy FFM binding + `ComposeStartupPreloader`):**
   - All `DcompNative` FFM downcalls bind lazily on first use so startup does not generate ~50 dynamic hidden stub classes before launching the GPU driver.
   - Immediately after `dcomp_global_init`, three parallel cold-start streams overlap across CPU cores with UI-thread `CanvasLayersComposeScene` setup:
     1. Native C++ `dcomp_prewarm_d3d12_async` initializes DXGI + `ID3D12Device` + `ID3D12CommandQueue` + fence + barrier allocators (~185–245 ms on RTX 4090). Any unconsumed prewarm bundle is automatically cleaned up on `dcomp_global_shutdown` / `dcomp_report_live_objects`.
     2. `ComposeStartupPreloader` warms `org.jetbrains.skiko.Library.load()` (~63–105 ms) and `org.jetbrains.skia.FontMgr.default` (~88 ms DirectWrite system font collection init) on a daemon thread so Frame 0 text layout does not stall on DirectWrite initialization.
     3. Short-lived daemon workers run parallel `Class.forName(name, false, cl)` over 2,111 verified zero-AWT framework classes (`host/src/main/resources/dev/composedcomp/startup-classes.txt`), cutting ~100–190 ms off non-AOT cold start (`914 ms` Stock AWT -> `593 ms` out-of-the-box `compose-dcomp`; `412 ms` with JDK 25 AOT Cache). Opt-out via `-Dcompose.dcomp.preloadClasses=false`.

---

## 6. Linux Wayland Backend (`libdcomp_host.so`, Pure Wayland — Zero X11 / Zero AWT)

Linux support uses the exact same versioned C ABI (`native/include/dcomp_host.h`), the exact same `:shims` module, and the exact same public Kotlin API (`runDirectCompositionWindow`, `CompositionPlane`, `NativeUnderlayPlane`), swapping only the native library (`libdcomp_host.so` vs `dcomp_host.dll`) and the Skiko surface backend (`DCOMP_BACKEND_WL_EGL` vs `DCOMP_BACKEND_D3D12`).

### 6.1 Verified Skiko `0.156.1` Linux Wayland-EGL Seam

Inspection of `skiko-awt-runtime-linux-x64:0.156.1` (`libskiko-linux-x64.so`) showed that `DirectContext.makeGL()` resolves GL functions via GLX (`glXGetProcAddress` / `XOpenDisplay`), which fails on pure Wayland without X11/XWayland. However, Skiko exports the exact public EGL-compatible entry points needed for pure Wayland:

| Layer | Verified JVM Symbol (`skiko-awt:0.156.1`) | Exported Native Symbol (`libskiko-linux-x64.so`) |
|---|---|---|
| Native EGL proc loader | `org.jetbrains.skia.GLAssembledInterface.createFromNativePointers(ctxPtr, fPtr)` | `Java_org_jetbrains_skia_GLAssembledInterfaceKt__1nCreateFromNativePointers` (`GrGLMakeAssembledInterface`) |
| Skia GLES3 context | `org.jetbrains.skia.DirectContext.makeGLWithInterface(iface)` | `Java_org_jetbrains_skia_DirectContext_1jvmKt__1nMakeGLWithInterface` (`GrDirectContexts::MakeGL`) |
| Default FBO target | `org.jetbrains.skia.BackendRenderTarget.makeGL(w, h, sampleCnt = 0, stencilBits = 8, fbId = 0, fbFormat = 0x8058)` | `Java_org_jetbrains_skia_BackendRenderTargetKt__1nMakeGL` |
| Surface wrapper | `Surface.makeFromBackendRenderTarget(ctx, rt, SurfaceOrigin.BOTTOM_LEFT, SurfaceColorFormat.RGBA_8888, ColorSpace.sRGB, props)` | `Java_org_jetbrains_skia_SurfaceKt__1nMakeFromBackendRenderTarget` |

- `libdcomp_host.so` links strictly against `libwayland-client`, `libwayland-egl`, `libwayland-cursor`, `libxkbcommon`, `libEGL`, `libGLESv2`, and **`libdbus-1.so.3`** (`dbus-1`, used asynchronously for XDG Desktop Portal color-scheme and double-click settings: `Settings.Read`, which every portal version has, one color-scheme read in flight at a time, a read that gets no reply (`NoReply`) sent once more 2 s later unless a change reads first, and writes sent on `POLLOUT` with zero-timeout I/O, so a stalled bus never holds the window's live event loop; connecting to the session bus as the window is created (`dbus_bus_get_private`) is synchronous; `COMPOSE_DCOMP_PORTAL_REPLY_TIMEOUT_MS` shortens the reads' 25 s reply deadline for the harness's L3-5 check) with **zero `libX11`, zero `libGLX`, zero `libxcb`**, enforced at link time via `-Wl,--no-undefined` and `-Wall -Wextra -Werror`. Because `libdbus-1.so.3` is directly linked, it must be present at runtime to load `libdcomp_host.so` (if no session bus or XDG portal service is running, portal queries fail cleanly and fall back to defaults).
- `dcomp_window_get_gl_handles` fills `DcompGLHandles` (88 bytes) with `wl_display*`, `wl_surface*`, `EGLDisplay`, `EGLContext`, and the C function pointer `wl_egl_get_proc` (`eglGetProcAddress` + `dlsym(libGLESv2)` fallback).
- EGL context binds `EGL_OPENGL_ES_API` (GLES 3.0) with `EGL_ALPHA_SIZE = 8`, `eglSwapInterval(0)` (so `eglSwapBuffers` never stalls the Wayland event loop), and `wl_surface_set_opaque_region(surface, nullptr)` for premultiplied-alpha transparency over underlay subsurfaces.

### 6.2 Wayland Protocol & Hardware Subsurface Architecture

```text
wl_surface (xdg_toplevel + zxdg_decoration_v1 SSD + wp_fractional_scale_v1 + wp_viewport)
 ├── wl_subsurface (CompositionPlaneLayer.Underlay — wl_subsurface_place_below, desync, wp_viewport)
 ├── Compose EGL surface (wayland-egl RGBA8 premultiplied <- Skiko GLES3 via GLAssembledInterface)
 └── wl_subsurface (CompositionPlaneLayer.Overlay  — wl_subsurface_place_above, desync, wp_viewport)
```

- **Protocol coverage (`wayland-scanner` codegen in `native/CMakeLists.txt`):** `xdg-shell`, `viewporter`, `fractional-scale-v1`, `cursor-shape-v1` (+ `tablet-unstable-v2`), `xdg-decoration-unstable-v1`, and optional `xdg-toplevel-icon-v1` (`wayland-protocols` 1.37+; `scripts/build_native_linux.sh` requires it with `-DDCOMP_REQUIRE_XDG_TOPLEVEL_ICON=ON`).
- **Event loop & cross-thread wakeup:** Race-free `wl_display_prepare_read()` + `poll(wl_fd, eventfd_wake_fd)` + `wl_display_read_events()`, delivering `wl_pointer` (including `axis_value120` high-res scrolling), `wl_keyboard` (`libxkbcommon` mapped to unified VK codes + UTF-32 + key repeat), `wl_touch`, and `wl_data_device` UTF-8/UTF-16 clipboard without spawning extra threads.
- **VSync pacing & 0-redraw idle:** Animated frames arm a `wl_surface::frame` callback before `eglSwapBuffers` (`eglSwapInterval(0)`); static Compose UI sleeps in `poll()` with **0 Compose presents/sec** while desynchronized (`wl_subsurface_set_desync`) underlay planes animate independently at 60 fps.
- **`wp_viewport` clipping hygiene:** Unclipped subsurfaces explicitly reset `wp_viewport_set_source(-1, -1, -1, -1)` so dynamic buffer resolution changes (e.g. video/synthetic underlay resize) always map the full buffer without stale cropping.
- **External renderer hooks:** `DirectCompositionWindowScope.nativeDisplayHandle` (`wl_display*`), `nativeSurfaceHandle` (`wl_surface*`), and `CompositionPlane.nativeVisualHandle` (subsurface `wl_surface*`) expose the raw Wayland handles under `@UnsafeNativeHandleApi` for `libmpv` (`MPV_RENDER_PARAM_WL_DISPLAY`), GStreamer, or custom EGL/Vulkan subsurfaces.

### 6.3 Verified Linux Hardware & Compositor Targets
- **Steam Deck (`host:deck`, SteamOS Linux 6.16 x86_64, real AMD RDNA2 `radeonsi, vangogh`, `kwin_wayland`):** Full `WaylandSuite` (`L1-1`..`L3-1`) passed inside a **42 MB zero-AWT `jlink` JRE** (`java.base,java.logging,jdk.unsupported`, excluding `java.desktop`), with `DISPLAY` unset, `isWarp=false`, **0 GL errors**, **0 leaked objects**, and **0 AWT classes loaded**.
- **Debian 13 (`host:debian-dev`, x86_64, `kwin_wayland`, Mesa `llvmpipe` software EGL):** Full `WaylandSuite` + real KDE `spectacle` compositor screenshot verification passed with **0 GL errors**, **0 leaks**, **0 blank resize frames across 60 steps**, and **0 Compose redraws during 2.0s static idle** while the `wl_subsurface` underlay animated at ~60 fps.

