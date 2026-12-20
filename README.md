# compose-dcomp

A standalone, zero-AWT **Win32 + DirectComposition + D3D12** window host for **Compose Multiplatform (Skiko)** on Windows (JVM, Java 25+ FFM).

`compose-dcomp` completely removes `java.awt` / `javax.swing` / `java.desktop` on Windows by hosting Compose Multiplatform's `CanvasLayersComposeScene` directly on a native Win32 `WS_EX_NOREDIRECTIONBITMAP` window backed by a flip-model DXGI composition swapchain, DirectComposition visual tree, and Skiko's Ganesh D3D12 `DirectContext`.

## Key Capabilities

- **Hardware visual-plane slots (`CompositionPlane` / `NativeUnderlayPlane`):** Attach external `IDXGISwapChain*` or `IDCompositionVisual*` surfaces (e.g. `libmpv` HDR video, WebView2, Vulkan/D3D12 viewports) behind or above alpha-blended Compose UI. Bounds, clip rects, z-order, and Compose frames commit atomically in the same `IDCompositionDesktopDevice::Commit()`.
- **True flip-model waitable frame pacing:** Uses `DXGI_SWAP_EFFECT_FLIP_DISCARD`, `DXGI_ALPHA_MODE_PREMULTIPLIED`, `DXGI_FORMAT_B8G8R8A8_UNORM`, and `DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT` — locking cleanly to high-refresh displays (e.g. **360 Hz**) with **0 Compose presents/sec** and **0% CPU** when static, even while an underlay animates at 60 fps.
- **Flash-free startup & live DWM-synchronized resize:** Hidden until Frame 0 is presented & committed, then synchronously resizes swapchain buffers during Win32's modal resize loop (`WM_ENTERSIZEMOVE` / `WM_SIZE`) and `WM_DPICHANGED` with **0 blank/white frames**.
- **Verified zero-AWT runtime:** **0** `java.awt.*` / `javax.swing.*` / `sun.awt.*` / `sun.java2d.*` / `java.datatransfer.*` classes loaded — verified both via `-Xlog:class+load` and under `--limit-modules java.base,java.logging,jdk.unsupported` (and minimal **46 MB** `jlink` runtimes without `java.desktop`).
- **Desktop hardening & fallback:** Per-Monitor DPI v2, full mouse/wheel/touch/modifier/shortcut/double-click/AltGr translation, Win32 cursors (`Win32PointerIcons`), UTF-16 Win32 clipboard, window placement & dark titlebar (`DWMWA_USE_IMMERSIVE_DARK_MODE`), uncaught frame exception handler (`DirectCompositionExceptionHandler`), `DXGI_ERROR_DEVICE_REMOVED` recovery, and WARP software D3D12 fallback.

## When to Use This (Honest Trade-Offs)

- **Best fit:** Windows-first Compose apps that need **hardware video/3D/WebView underlays** beneath translucent Compose UI, **120–360 Hz tear-free flip-model frame pacing**, **flash-free DWM resize**, or **`java.desktop`-free `jlink` packaging**.
- **Not a silver bullet for JVM/D3D12 startup or RAM:** Eliminating AWT saves ~76–321 ms of cold start and ~32–56 MB RAM, but HotSpot JVM + ~4,500 Compose classes + Skiko + NVIDIA's D3D12 driver (`nvwgf2umx.dll` / `nvgpucomp64.dll`, ~184–245 ms & ~75 MB WS even in bare C++) still set the baseline (~412 ms / ~217 MB with JDK 25 AOT Cache). For standard forms/CRUD apps, stock Compose Desktop + JDK 25 AOT Cache is simpler and avoids maintaining CMP/Skiko version-coupled shims.

---

## Benchmarks vs. Stock Compose Desktop (AWT/Swing)

Measured on Windows 11 (`x64`), NVIDIA RTX 4090 @ 360 Hz, JDK `25.0.4`, Compose Multiplatform `1.13.0`, Skiko `0.156.1` (identical Compose UI, 5-run median for startup):

| Metric | `compose-dcomp` | Stock Compose (AWT) | Delta |
|---|---:|---:|---:|
| **360 Hz VSync animated pacing** (2.0s steady) | **360.5 fps** (`p50=2.76ms`, `jitter=2.11ms`) | 76.6 fps (`p50=8.46ms`, `jitter=22.77ms`) | **4.7× FPS, 10.8× lower jitter** |
| **Static idle + 60 fps hardware underlay** | **0 Compose presents/s**, 59 fps underlay | N/A (not supported natively in AWT) | Atomic 2-plane DComp |
| **Static idle CPU (2.0s)** | **0.0% CPU**, 221.5 MB WS | 0.0% CPU, 244.5 MB WS | -23.0 MB WS |
| **Cold start, no AOT Cache** (default JVM) | **592.6 ms** (`547.9 ms` w/ `TieredStopAtLevel=1`) | 913.7 ms (`860.4 ms` w/ `TieredStopAtLevel=1`) | **-321.1 ms (-35.1%)** |
| **Cold start + JDK 25 AOT Cache** (`-XX:AOTCache`) | **412.2 ms** (min `406.4 ms`) | 488.2 ms (min `482.2 ms`) | **-76.0 ms (-15.6%)** |
| **Working Set / Private Commit** (AOT + `SerialGC` + `CompactObjectHeaders`) | **217.1 MB WS** / **255.8 MB Priv** (~8 MB live heap) | 249.4 MB WS / 303.8 MB Priv | **-32.3 MB WS**, **-48.0 MB Priv** |
| **Minimal `jlink` JRE size** (excl. vs incl. `java.desktop`) | **46.1 MB** | 77.5 MB | **-31.4 MB (-40.5%)** |
| **AOT Cache size** (`jlink`) | **40.3 MB** | 49.8 MB | **-9.5 MB (-19.1%)** |
| **AWT/Swing/Java2D/Datatransfer classes loaded** | **0** | 703 | **Zero AWT** |
| **Live JVM threads** | **12** | 19 | **-7 threads** |

---

## Architecture & Repository Layout

```text
IDCompositionTarget (HWND, WS_EX_NOREDIRECTIONBITMAP)
 └── root_visual
      ├── underlay_root_visual  (CompositionPlaneLayer.Underlay — e.g. libmpv, D3D12/Vulkan)
      ├── compose_visual        (DXGI flip-model premultiplied-alpha swapchain <- Skiko D3D12)
      └── overlay_root_visual   (CompositionPlaneLayer.Overlay — e.g. WebView2 / native HUD)
```

- [`native/`](native/) — Zero-external-dependency C++20 DLL (`dcomp_host.dll`, ~92 KB) built with CMake/MSVC (`/W4 /WX`), exposing a flat, versioned C ABI (`DCOMP_HOST_ABI_VERSION = 1`). Includes async D3D12 prewarm (`dcomp_prewarm_d3d12_async`) and a minimal COM `ID3D12Device` proxy fixing upstream Skiko `0.156.1` D3D12 validation issues with zero `ID3D12InfoQueue` suppressions.
- [`shims/`](shims/) — Minimal zero-AWT classpath shims + high-priority `Win32MainDispatcherFactory` (`Dispatchers.Main`) for residual CMP `1.13.0` desktop seams (including `CMP-10678` `RectManager` delayed callbacks, clipboard, cursors, locale, wheel scroll, and `BasicTextField`).
- [`host/`](host/) — Public Kotlin JVM library (`explicitApi()`): Java 25 FFM bindings (`java.lang.foreign`) with lazy downcalls, single-threaded Win32 `CoroutineDispatcher` + `Delay`, parallel startup preloader (`Library.load` + DirectWrite `FontMgr.default` + zero-AWT class preloading), Skiko D3D12 surface host, `CanvasLayersComposeScene` driver, `Win32PointerIcons`, `DirectCompositionWindow`, and `NativeUnderlayPlane`.
- [`sample/`](sample/) — Standalone interactive demo rendering animated Compose UI, `BasicTextField`, `LazyColumn`, and translucent OSD controls over a live 60 fps synthetic D3D12/DXGI underlay plane.
- [`harness/`](harness/) — Automated Windows verification suite (`m1`, `m2`, `m3`, `all`) testing zero-AWT loading, `--limit-modules` without `java.desktop`, D3D12 Debug Layer 0-error / 0-leak hygiene, 60-step drag-resize frame captures, 360 Hz pacing, 0-redraw idle, overlay/clip planes, device-loss recovery, real Win32 window/cursor/DPI truth checks, exception resilience, 8-thread `RectManager` stress, and WARP fallback.
- [`scripts/`](scripts/) — Parameterized PowerShell scripts for MSVC/CMake DLL builds and interactive Session 1 harness runs.

See [DESIGN.md](DESIGN.md) for the verified Skiko `0.156.1` / Compose Multiplatform `1.13.0` architecture, C ABI contract, and engineering notes.

---

## Prerequisites (Windows 10/11 x64 / arm64)

- **JDK 25+** (Java Foreign Function & Memory API)
- **Visual Studio 2022+** (C++20 MSVC toolchain + Windows 10/11 SDK) + **CMake 3.24+** & Ninja (or NMake)
- **Gradle 9+** (targets Kotlin `2.4.21`, Compose Multiplatform `1.13.0`, `kotlinx-coroutines` `1.11.0`)
- Optional for Debug Layer checks: Windows Graphics Tools (`d3d12SDKLayers.dll`, `DXGIDebug.dll`)

---

## Building & Running on Windows

### 1. Build the native DLL (`native/build/dcomp_host.dll`)
```powershell
pwsh -NoProfile -File scripts/build_native.ps1 -Config Release -Arch x64
```
When `:host:jar` runs after `build_native.ps1`, it bundles `dcomp_host.dll` into `/natives/windows-{x64,arm64}/dcomp_host.dll` and extracts it to a SHA-256 content-hashed cache directory on first run (or load an explicit path via `-Dcompose.dcomp.native.path=...`).

### 2. Run unit tests
```powershell
gradle :shims:test :host:test
```

### 3. Run the interactive sample app
```powershell
gradle :sample:run
# (or alias: gradle :sample:runSample)
```
Supported sample flags:
- `--debug-layer` — enable D3D12 Debug Layer + live object reporting on exit
- `--prefer-warp` — force WARP software D3D12 adapter (`Microsoft Basic Render Driver`)
- `--static-ui` — disable Compose animations (proves 0 Compose presents/sec while the 60 fps underlay animates)
- `--no-underlay` — Compose-only without the synthetic underlay plane
- `--auto-exit-frames <N>` / `--auto-exit-ms <ms>` — deterministic exit for automation/profiling

### 4. Run the automated Windows verification harness
Must run inside an interactive Windows desktop session (required for DirectComposition/DWM):
```powershell
gradle :harness:runHarness -Psuite=all
```
Or over SSH via Task Scheduler in Session 1:
```powershell
pwsh -NoProfile -File scripts/run_harness_suite.ps1 -Suite all
```

---

## Minimal Usage Example

```kotlin
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import dev.composedcomp.*
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

@OptIn(UnsafeNativeHandleApi::class)
fun main() {
    val state = DirectCompositionWindowState(
        initialTitle = "Zero-AWT DirectComposition",
        initialDarkTitleBar = true,
    )

    runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(widthDp = 1280, heightDp = 720),
    ) {
        var underlay by remember { mutableStateOf<CompositionPlane?>(null) }
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }

        DisposableEffect(Unit) {
            val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val synth = createSyntheticUnderlay(1280, 720)
            plane.attachDxgiSwapChain(synth.swapChainHandle)
            synth.renderFrame(0f)
            synthRef.set(synth)
            underlay = plane
            onDispose {
                underlay = null
                synthRef.getAndSet(null)?.close()
                plane.close()
            }
        }

        Box(Modifier.fillMaxSize()) {
            underlay?.let { plane ->
                NativeUnderlayPlane(
                    plane = plane,
                    modifier = Modifier.fillMaxSize(),
                    punchTransparentHole = true,
                    onBoundsPxChanged = { rect ->
                        synthRef.get()?.resize(rect.width.roundToInt(), rect.height.roundToInt())
                    },
                )
            }
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(16.dp)
                    .background(Color(0xAA0B101C))
                    .padding(12.dp)
            ) {
                BasicText("Alpha-Blended Compose OSD", style = TextStyle(color = Color.White))
            }
        }
    }
}
```

External native renderers (e.g. `libmpv`, WebView2, custom D3D12/Vulkan presenters) integrate through `@UnsafeNativeHandleApi` escape hatches on `DirectCompositionWindowScope` (`hwnd`, `d3d12DeviceHandle`, `d3d12CommandQueueHandle`) and `CompositionPlane` (`nativeVisualHandle`, `attachDxgiSwapChain`, `attachCompositionVisual`).

---

## Important Consumer Notes

1. **`:shims` Classpath Ordering:** Place the `:shims` JAR **before** `org.jetbrains.compose.ui:ui-desktop`, `foundation-desktop`, and `skiko-awt` on the runtime classpath (see [`sample/build.gradle.kts`](sample/build.gradle.kts)). `runDirectCompositionWindow` verifies this at startup and fails fast if `:shims` is shadowed.
2. **JVM Flag:** Pass `--enable-native-access=ALL-UNNAMED` (or target module) for Java 25 FFM.
3. **Production Packaging & Startup Flags (JDK 25+):**
   - Minimal `jlink` runtime without `java.desktop`: `--add-modules java.base,java.logging,jdk.unsupported` (~46 MB).
   - JDK 25 AOT Cache (JEP 483/514/515): train with `-XX:AOTCacheOutput=app.aot` (JAR-only classpath), then run with `-XX:AOTCache=app.aot -XX:+UseCompactObjectHeaders -Xms16m -Xmx256m` (and optionally `-XX:+UseSerialGC` for lowest private commit).
   - Parallel framework class preloading is enabled by default; disable with `-Dcompose.dcomp.preloadClasses=false`.
4. **Single Active Window Constraint:** `runDirectCompositionWindow` currently enforces one active window per JVM process (sequential windows are supported).
5. **Avoid AWT-Dependent APIs:** In zero-AWT mode, avoid `Key.toString()` / `KeyEvent.toString()` (calls `java.awt.event.KeyEvent.getKeyText`), `toAwtImage()`, `EmbeddedFontFamily`, `SwingPanel`, `LocalWindowExceptionHandlerFactory`, and `-Dskiko.rendering.laf.global=true`.

---

## Explicit Non-Goals

Not implemented in this initial version (raw `hwnd` and native handles are exposed under `@UnsafeNativeHandleApi` as extension hooks):
- Full CJK TSF/IMM32 IME composition & candidate window positioning
- Windows UI Automation (UIA) accessibility provider tree
- OLE drag-and-drop
- Custom non-client titlebar hit-testing / Win11 Snap Layouts / Mica backdrop materials
- Multi-window shared D3D12 device hosting
- macOS or Linux backends (Windows-only by design)

---

## License

Apache License 2.0 — see [LICENSE](LICENSE).
