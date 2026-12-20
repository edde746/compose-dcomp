# compose-dcomp

A standalone, zero-AWT native window host for **Compose Multiplatform (Skiko)** on **Windows** (**Win32 + DirectComposition + D3D12**) and **Linux Wayland** (**Wayland + EGL/GLES 3.0 + `wl_subsurface`**) targeting Java 25+ FFM.

`compose-dcomp` completely eliminates `java.awt` / `javax.swing` / `java.desktop` (and X11/XWayland on Linux) by hosting Compose Multiplatform's `CanvasLayersComposeScene` directly on native compositor surfaces backed by Skiko's Ganesh GPU `DirectContext`:
- **Windows 10/11 (`x64` prebuilt; `arm64` source-portable):** `WS_EX_NOREDIRECTIONBITMAP` Win32 window + DXGI flip-model composition swapchain + DirectComposition visual tree + Skiko D3D12 (`DirectContext.makeDirect3D`).
- **Linux Wayland (`x64` prebuilt; `arm64` source-portable, Wayland-only):** `xdg-shell` + `wayland-egl` (GLES 3.0) + `wl_subsurface`/`wp_viewport` + Skiko GLES (`GLAssembledInterface` + `DirectContext.makeGLWithInterface`), running cleanly with `DISPLAY` unset.

## Key Capabilities

- **Hardware visual-plane slots (`CompositionPlane` / `NativeUnderlayPlane`):** Attach external native surfaces — `IDXGISwapChain*` / `IDCompositionVisual*` on Windows, or `wl_surface*` subsurfaces (`libmpv`, GStreamer, Vulkan/EGL viewports) on Linux Wayland — behind or above alpha-blended Compose UI. Bounds, clip rects, z-order, and Compose frames commit atomically (`IDCompositionDesktopDevice::Commit()` on Windows; `wl_subsurface` + `wp_viewport` commit on Wayland).
- **True compositor frame pacing & 0-redraw idle:** Waitable DXGI flip-model (`DXGI_SWAP_EFFECT_FLIP_DISCARD`, `DXGI_ALPHA_MODE_PREMULTIPLIED`) on Windows and `wl_surface::frame` callbacks (`eglSwapInterval(0)`) on Wayland — locking cleanly to high-refresh displays (e.g. **360 Hz** on Windows) with **0 Compose presents/sec** and **0% CPU** when static, even while a hardware underlay animates independently at 60 fps.
- **Flash-free startup & live synchronized resize:** Hidden until Frame 0 is presented & committed, then resizes synchronously (`WM_ENTERSIZEMOVE` / `WM_SIZE` / `WM_DPICHANGED` on Windows; `xdg_surface::configure` / `wp_fractional_scale_v1` on Wayland) with **0 blank/white frames**.
- **Verified zero-AWT (and zero-X11 on Linux) runtime:** **0** `java.awt.*` / `javax.swing.*` / `sun.awt.*` / `sun.java2d.*` / `java.datatransfer.*` classes loaded — verified on both Windows and Linux Wayland (including real Steam Deck AMD RDNA2 hardware) via `-Xlog:class+load`, `--limit-modules java.base,java.logging,jdk.unsupported`, and minimal **42–46 MB** `jlink` runtimes without `java.desktop`.
- **Desktop hardening & fallback:** Per-Monitor DPI v2 / `wp_fractional_scale_v1`, full mouse/wheel/touch/modifier/shortcut translation (`libxkbcommon` on Linux), native cursors (`IDC_*` / `wp_cursor_shape_v1`), system clipboard (Win32 UTF-16 / `wl_data_device`), window placement/icons/decorations (`DWMWA_USE_IMMERSIVE_DARK_MODE` / `zxdg_decoration_v1` / `xdg_toplevel_icon_v1`), uncaught frame exception handler (`DirectCompositionExceptionHandler`), graphics context recreation (`DXGI_ERROR_DEVICE_REMOVED` / `EGL_CONTEXT_LOST`), and software fallback (WARP / Mesa `llvmpipe`).

## When to Use This (Honest Trade-Offs)

- **Best fit:** Desktop Compose apps on Windows and/or Linux Wayland that need **hardware video/3D/WebView underlays** beneath translucent Compose UI, **high-refresh tear-free frame pacing**, **flash-free resize**, **pure Wayland without XWayland**, or **`java.desktop`-free `jlink` packaging**.
- **Not a silver bullet for JVM/GPU startup or RAM:** Without AOT Cache, removing AWT cuts cold start by ~321–400 ms (-28% to -35%); **with JDK 25 AOT Cache**, cold start is ~76 ms faster on Windows (`412 ms` vs `488 ms`) and roughly tied on Linux (`439 ms` vs `445 ms`), while steady-state RAM is ~32–48 MB lower on Windows and roughly parity on Linux (~286 MB RSS, dominated by Mesa + HotSpot + Compose). For standard forms/CRUD apps, stock Compose Desktop + JDK 25 AOT Cache is simpler and avoids maintaining CMP/Skiko version-coupled shims.

---

## Benchmarks & Verified Hardware Results

### Windows: `compose-dcomp` vs. Stock Compose Desktop (AWT/Swing)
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

### Linux Wayland: `compose-dcomp` vs. Stock Compose Desktop (AWT/XWayland)
Measured on **Steam Deck OLED** (`x64`), AMD Custom APU 0932 (RDNA2 `radeonsi, vangogh`), **90.004 Hz** OLED display, SteamOS 6.16, KDE `kwin_wayland` + XWayland, JDK `25.0.5.1`, Compose Multiplatform `1.13.0`, Skiko `0.156.1` (identical `960×600` Compose UI; `compose-dcomp` on pure Wayland with `DISPLAY` unset, Stock Compose on XWayland `DISPLAY=:0` with `renderApi=OPENGL`):

| Metric | `compose-dcomp` (Pure Wayland) | Stock Compose (AWT/XWayland) | Delta |
|---|---:|---:|---:|
| **Pure Wayland (`DISPLAY` unset)** | **Runs natively (`WAYLAND_DISPLAY`)** | Crashes (`HeadlessException`) | Zero XWayland required |
| **Native C++ Wayland-EGL floor** (5-run median) | **77.0 ms** (min `72.7 ms`, `14.3 MB` PrivDirty, `44.7 MB` PSS) | — | ~3.7× faster init than Win D3D12 |
| **Cold start, no AOT Cache** (default JVM, 5-run median) | **1,015.9 ms** (min `1,007.4 ms`) | 1,416.3 ms (min `1,415.1 ms`) | **-400.4 ms (-28.3%)** |
| **Cold start + JDK 25 AOT Cache** (`SerialGC` + `CompactObjectHeaders`, 5-run median) | **438.8 ms** (min `427.5 ms`) | 444.5 ms\* (min `395.0 ms`) | **-5.7 ms (-1.3%)** |
| **90 Hz VSync pacing — light animation** (2.0s steady) | **90.1 fps** (`p50=11.10ms`, `p99=12.24ms`, `stddev=0.36ms`, `jitter=1.14ms`) | `withFrameNanos`: 90.2 fps / `drawBehind`: **3.7 fps** (`p50=266.6ms`)\*\* | Locked 90 Hz real presents |
| **90 Hz VSync pacing — 60-row `LazyColumn`** (2.0s steady) | **76.1 fps** (`p50=12.12ms`, run 2: `58.5 fps`) | `drawWithContent`: **3.7 fps** (`p50=268.4ms`)\*\* | 20× actual paint rate |
| **2.0s static idle (Compose only)** | **0 redraws/s**, **0.5% CPU**, `285.6 MB` RSS / `173.1 MB` PSS / `130.0 MB` PrivDirty | **0 redraws/s**, **1.0% CPU**, `286.6 MB` RSS / `171.5 MB` PSS / `127.4 MB` PrivDirty | RAM parity (`-1.0 MB` RSS) |
| **2.0s static idle + 60 fps `wl_subsurface` underlay** | **0 Compose presents/s**, **57.5 fps** (`115` frames), `10.5%` CPU (SHM fill) | N/A (not supported natively in AWT) | Atomic 2-plane Wayland subsurface |
| **Minimal `jlink` JRE size** (excl. vs incl. `java.desktop`) | **41.3 MiB** (`43.3 MB`) | 69.8 MiB (`73.2 MB`) | **-28.5 MiB (-40.8%)** |
| **JDK 25 AOT Cache size** (`jlink`) | **44 MB** (`45.3 MB`) | 49 MB | **-5 MB (-10.2%)** |
| **AWT/Swing/Java2D/Datatransfer classes loaded** | **0** | 756 | **Zero AWT** |
| **Live threads at idle** (incl. Mesa `radeonsi` threads) | **30** | 45 | **-15 threads** |

<sub>\* `compose-dcomp` timestamps Frame 0 after `surface.flushAndSubmit()` + `eglSwapBuffers()`, whereas Stock AWT's callback fires inside `drawWithContent` before GLX swap.<br>\*\* On KDE `kwin_wayland` + XWayland, Stock Compose's `withFrameNanos` clock ticked at 90.2 fps while actual `drawBehind`/`drawWithContent` repaints were throttled to 3.7 fps (`~267 ms` period).</sub>

#### Linux Verification Matrix (`DISPLAY` Unset)
Verified across both **Steam Deck OLED (`radeonsi, vangogh`, SteamOS 6.16, `kwin_wayland`, 41.3 MiB zero-AWT `jlink` JRE)** and **Debian 13 (`kwin_wayland`, Mesa `llvmpipe` + KDE `spectacle` compositor capture)**:
- **Zero AWT / Zero `java.desktop` / Zero X11:** `L1-1` (`-Xlog:class+load`) and `L1-2` (`--limit-modules java.base,java.logging,jdk.unsupported`) pass with `DISPLAY` unset, **0 AWT/Swing/Java2D classes**, **0 GL errors**, **0 native leaks**.
- **2-plane `wl_subsurface` compositing & 60-step resize (`L1-3`, `L2-1`):** 60/60 captured steps, **0 blank frames**, **0 underlay bounds desyncs**, pixel-exact alignment verified in live KDE `spectacle` screenshots.
- **Idle & plane lifecycle (`L2-2`, `L2-3`, `L3-1`):** **0 Compose presents** during 2.0s static idle while desynchronized `wl_subsurface` underlay runs ~60 fps, overlay + clip + EGL/Skiko recreation, `Dispatchers.Main`, Wayland clipboard roundtrip, `DirectCompositionExceptionHandler` recovery, and 8-thread `RectManager` stress — **0 GL errors, 0 leaks**.

---

## Architecture & Repository Layout

```text
Windows (dcomp_host.dll)                         Linux Wayland (libdcomp_host.so)
───────────────────────────────────────────────  ────────────────────────────────────────────────
IDCompositionTarget (WS_EX_NOREDIRECTIONBITMAP)  wl_surface (xdg_toplevel + zxdg_decoration_v1)
 └── root_visual                                  ├── wl_subsurface (Underlay, desync, wp_viewport)
      ├── underlay_root_visual (Underlay)         ├── Compose wayland-egl RGBA8 <- Skiko GLES3
      ├── compose_visual (DXGI <- Skiko D3D12)    └── wl_subsurface (Overlay,  desync, wp_viewport)
      └── overlay_root_visual  (Overlay)
```

- [`native/`](native/) — Dual-platform CMake + C++20 native host exposing one flat, versioned C ABI (`DCOMP_HOST_ABI_VERSION = 1`):
  - **Windows (`dcomp_host.dll`, MSVC `/W4 /WX`):** Win32, DirectComposition, D3D12, DXGI flip-model swapchain, async prewarm (`dcomp_prewarm_d3d12_async`), and minimal `ID3D12Device` proxy for Skiko `0.156.1` with zero `ID3D12InfoQueue` suppressions.
  - **Linux Wayland (`libdcomp_host.so`, Clang/GCC `-Wall -Wextra -Werror -Wl,--no-undefined`):** Pure Wayland client (`wayland-scanner` protocol codegen), Wayland-EGL + GLES 3.0, `wl_subsurface` + `wp_viewport`, `libxkbcommon`, `wl_data_device` clipboard, zero `libX11`/`libGLX`.
- [`shims/`](shims/) — OS-agnostic zero-AWT classpath shims + high-priority `Win32MainDispatcherFactory` (`Dispatchers.Main`) for residual CMP `1.13.0` desktop seams (`CMP-10678` `RectManager` delayed callbacks, clipboard, cursors, locale, wheel scroll, `BasicTextField`).
- [`host/`](host/) — Cross-platform Kotlin JVM library (`explicitApi()`): Java 25 FFM bindings (`java.lang.foreign`) with lazy downcalls, single-threaded UI `CoroutineDispatcher` + `Delay`, parallel startup preloader, dual-backend Skiko surface host (D3D12 on Windows, `GLAssembledInterface` + GLES 3.0 on Linux Wayland), `CanvasLayersComposeScene` driver, `DirectCompositionWindow`, and `NativeUnderlayPlane`.
- [`sample/`](sample/) — Standalone interactive demo rendering animated Compose UI, `BasicTextField`, `LazyColumn`, and translucent OSD controls over a live 60 fps synthetic hardware underlay plane on both Windows and Linux Wayland.
- [`harness/`](harness/) — Automated verification suites for Windows (`m1`, `m2`, `m3`, `all`) and Linux Wayland (`linux`, `all`).
- [`scripts/`](scripts/) — Build & verification scripts for Windows (`build_native.ps1`, `run_harness_suite.ps1`) and Linux Wayland (`build_native_linux.sh`, `run_harness_linux.sh`).

See [DESIGN.md](DESIGN.md) for the verified Skiko `0.156.1` / Compose Multiplatform `1.13.0` architecture, C ABI contract, and Windows + Wayland engineering notes.

---

## Building & Running

### Windows (Windows 10/11 `x64` / `arm64`)

**Prerequisites:** JDK 25+, Visual Studio 2022+ (MSVC C++20 + Windows 10/11 SDK), CMake 3.24+, Gradle 9+ (optional: Windows Graphics Tools for D3D12 Debug Layer).

```powershell
# 1. Build native/build/dcomp_host.dll
pwsh -NoProfile -File scripts/build_native.ps1 -Config Release -Arch x64

# 2. Run unit tests
gradle :shims:test :host:test

# 3. Run the interactive sample app
gradle :sample:run

# 4. Run the automated Windows verification harness (interactive desktop session)
gradle :harness:runHarness -Psuite=all
# Or over SSH in Session 1:
pwsh -NoProfile -File scripts/run_harness_suite.ps1 -Suite all
```

### Linux (Wayland-Only `x64` / `arm64`)

**Prerequisites:** JDK 25+, Clang or GCC (C++20), CMake 3.24+, Ninja, `pkg-config`, `wayland-scanner`, `wayland-protocols`, and dev headers for `wayland-client`, `wayland-egl`, `wayland-cursor`, `xkbcommon`, `egl`, `glesv2`, plus a live Wayland compositor (`WAYLAND_DISPLAY` set; `DISPLAY` is not required).

```bash
# 1. Build native/build/libdcomp_host.so
./scripts/build_native_linux.sh

# 2. Run unit tests
gradle :shims:test :host:test

# 3. Run the interactive sample app (pure Wayland, DISPLAY unset)
env -u DISPLAY gradle :sample:run

# 4. Run the automated Linux Wayland verification harness (pure Wayland, DISPLAY unset)
./scripts/run_harness_linux.sh linux
```

When `:host:jar` runs after the native build, it bundles `dcomp_host.dll` or `libdcomp_host.so` into `/natives/<os>-<arch>/` and extracts it to a SHA-256 verified cache directory on first run (override with `-Dcompose.dcomp.native.path=...`). Published CI artifacts currently ship prebuilt `windows-x64` and `linux-x64` binaries; `arm64` targets can be built locally from source with `-Arch arm64` (Windows) or `./scripts/build_native_linux.sh` (Linux arm64).

**Sample flags:** `--debug-layer`, `--prefer-warp` (WARP on Windows / `LIBGL_ALWAYS_SOFTWARE=1` on Linux), `--static-ui`, `--no-underlay`, `--auto-exit-frames <N>`, `--auto-exit-ms <ms>`.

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
        initialTitle = "Zero-AWT Compose Host",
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

External native renderers (e.g. `libmpv`, WebView2, custom D3D12/EGL/Vulkan presenters) integrate through `@UnsafeNativeHandleApi` escape hatches on `DirectCompositionWindowScope` (`hwnd`, `nativeDisplayHandle`, `nativeSurfaceHandle`, `d3d12DeviceHandle`, `d3d12CommandQueueHandle`) and `CompositionPlane` (`nativeVisualHandle`, `attachDxgiSwapChain`, `attachCompositionVisual`).

---

## Important Consumer Notes

1. **`:shims` Classpath Ordering:** Place the `:shims` JAR **before** `org.jetbrains.compose.ui:ui-desktop`, `foundation-desktop`, and `skiko-awt` on the runtime classpath (see [`sample/build.gradle.kts`](sample/build.gradle.kts)). `runDirectCompositionWindow` verifies this at startup and fails fast if `:shims` is shadowed.
2. **JVM Flag:** Pass `--enable-native-access=ALL-UNNAMED` (or target module) for Java 25 FFM.
3. **Production Packaging & Startup Flags (JDK 25+):**
   - Minimal `jlink` runtime without `java.desktop`: `--add-modules java.base,java.logging,jdk.unsupported` (~42 MB on Linux, ~46 MB on Windows).
   - JDK 25 AOT Cache (JEP 483/514/515): train with `-XX:AOTCacheOutput=app.aot` (JAR-only classpath), then run with `-XX:AOTCache=app.aot -XX:+UseCompactObjectHeaders -Xms16m -Xmx256m`.
   - Parallel framework class preloading is enabled by default; disable with `-Dcompose.dcomp.preloadClasses=false`.
4. **Single Active Window Constraint:** `runDirectCompositionWindow` currently enforces one active window per JVM process (sequential windows are supported).
5. **Avoid AWT-Dependent APIs:** In zero-AWT mode, avoid `Key.toString()` / `KeyEvent.toString()` (calls `java.awt.event.KeyEvent.getKeyText`), `toAwtImage()`, `EmbeddedFontFamily`, `SwingPanel`, `LocalWindowExceptionHandlerFactory`, and `-Dskiko.rendering.laf.global=true`.

---

## Explicit Non-Goals

Not implemented in this initial version (raw platform handles are exposed under `@UnsafeNativeHandleApi` as extension hooks):
- X11 / XWayland Linux backend (Linux support is intentionally Wayland-only)
- macOS backend
- Full CJK IME composition & candidate window positioning (TSF/IMM32 / `zwp_text_input_v3`)
- Accessibility provider tree (Windows UIA / Linux AT-SPI)
- Drag-and-drop (OLE / `wl_data_device` DnD)
- Custom non-client titlebar hit-testing / Win11 Snap Layouts / Mica backdrop materials
- Multi-window shared device hosting

---

## License

Apache License 2.0 — see [LICENSE](LICENSE).
