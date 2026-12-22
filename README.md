# compose-dcomp

A zero-AWT native window host for **Compose Multiplatform** on **Windows** (Win32 + DirectComposition + D3D12) and **Linux** (pure Wayland + EGL/GLES 3.0), built on Java 25 FFM.

It replaces AWT/Swing (and XWayland on Linux) so Compose renders directly onto compositor-managed GPU surfaces.

## Why use it

- **Hardware video & 3D underlays:** Host native surfaces (`libmpv`, Vulkan/D3D12/EGL viewports) behind alpha-blended Compose UI, resized atomically in the same compositor frame.
- **High-refresh VSync & zero idle redraws:** Locks cleanly to 90–360 Hz displays and presents **0 Compose frames/s** when static, even while an underlay animates at 60 fps.
- **Flash-free startup & live resize:** Stays hidden until Frame 0 is ready and resizes synchronously with zero white flashes.
- **Zero `java.desktop` or X11:** Loads no AWT/Swing classes, runs on Linux with `DISPLAY` unset, and cuts minimal `jlink` runtimes by ~40% (41–46 MB).

> **When *not* to use it:** For standard desktop apps without video/3D underlays or high-refresh needs, stock Compose Desktop with a JDK 25 AOT Cache is simpler and nearly as fast to start. `compose-dcomp` trades simplicity for compositor control, pure Wayland, and `java.desktop`-free packaging.

## Quick Start

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven("https://maven.edde746.dev/") { content { includeGroup("dev.edde746") } }
        google()
        mavenCentral()
    }
}
```

```kotlin
// build.gradle.kts
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.compose") version "2.4.21"
}

kotlin { jvmToolchain(25) }

dependencies {
    implementation("dev.edde746:compose-dcomp-host:0.5.0")
    // One per platform you ship: windows-x64, windows-arm64, linux-x64, linux-arm64
    runtimeOnly("org.jetbrains.skiko:skiko-awt-runtime-windows-x64:0.156.1")
}

// compose-dcomp-shims must precede the Compose jars it replaces
val shims = configurations.runtimeClasspath.get().incoming.artifactView {
    componentFilter { it is ModuleComponentIdentifier && it.module == "compose-dcomp-shims" }
}.files
sourceSets.main { runtimeClasspath = shims + runtimeClasspath }

tasks.register<JavaExec>("run") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "MainKt"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
```

```kotlin
// Main.kt
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.runDirectCompositionWindow

fun main() {
    runDirectCompositionWindow(DirectCompositionWindowState(initialTitle = "Hello Compose")) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            BasicText("Compose without AWT")
        }
    }
}
```

### Placing a native surface behind Compose

A plane shows content that your own renderer (`libmpv`, a D3D12, EGL or Vulkan engine) produces. The renderer is
yours; compose-dcomp positions, scales, clips and stacks it together with the Compose frame.

```kotlin
/** Your renderer. It attaches itself to the plane it was opened for. */
interface VideoRenderer : AutoCloseable {
    fun resize(widthPx: Int, heightPx: Int)
}

@Composable
fun DirectCompositionWindowScope.VideoSurface(
    modifier: Modifier = Modifier,
    open: (CompositionPlane, IntSize) -> VideoRenderer,
) {
    var plane by remember { mutableStateOf<CompositionPlane?>(null) }
    DisposableEffect(Unit) {
        val created = createPlane(CompositionPlaneLayer.Underlay)
        plane = created
        onDispose { created.close() }
    }

    plane?.let { target ->
        var renderer by remember { mutableStateOf<VideoRenderer?>(null) }
        var size by remember { mutableStateOf(IntSize.Zero) }

        DisposableEffect(size != IntSize.Zero) {
            if (size != IntSize.Zero) renderer = open(target, size)
            val graphics = addGraphicsLifecycleListener(
                onBeforeRelease = { renderer?.close(); renderer = null },
                onAfterRecreate = { if (size != IntSize.Zero) renderer = open(target, size) },
            )
            onDispose { graphics.close(); renderer?.close(); renderer = null }
        }

        NativeUnderlayPlane(target, modifier, onBoundsPxChanged = { bounds ->
            val old = size
            size = IntSize(bounds.width.roundToInt().coerceAtLeast(1), bounds.height.roundToInt().coerceAtLeast(1))
            // Never declare more pixels than the attached buffer has
            target.setContentSizePx(minOf(old.width, size.width), minOf(old.height, size.height))
            renderer?.resize(size.width, size.height) // must present before returning, even if the size is unchanged
            target.setContentSizePx(size.width, size.height)
        })
    }
}
```

- **Windows:** create a composition swapchain on `d3d12DeviceHandle` or your own device and pass it to `plane.attachDxgiSwapChain(pointer)`.
- **Linux:** render into the `wl_surface` at `plane.nativeVisualHandle` on the display `nativeDisplayHandle`. Only your renderer may attach buffers to it or commit it, and it must not create its own `wp_viewport`, because the host uses that to scale and crop.
- **Device loss (Windows):** release *everything* derived from `d3d12DeviceHandle` in `onBeforeRelease`. While any reference to a removed device survives, Windows refuses to create a new one on that GPU and the window falls back to software rendering.
- **Pixels:** bounds are physical pixels and change with DPI and window size. `onBoundsPxChanged` also fires when only the visible part changes, for example while scrolling. On Wayland a new size or crop shows with the renderer's next commit, so a paused renderer must present its frame again. `setContentSizePx` declares the size of the content currently attached, so it can be scaled and cropped. Never declare more pixels than the attached buffer has: Wayland treats that as a fatal protocol error. When resizing, shrink the declared size first, present the new buffer, then declare its full size.

[`sample/`](sample/) and [`testkit/`](testkit/) contain a complete producer for both platforms.

### Closing, failures and session end

`onCloseRequest` receives a `DirectCompositionCloseReason`. By default it closes the window. To finish work first, pass your own and call `state.close()` when done; until then the UI thread and `Dispatchers.Main` keep running.

```kotlin
runDirectCompositionWindow(state, onCloseRequest = { reason ->
    when (reason) {
        DirectCompositionCloseReason.User -> if (!hasUnsavedChanges) state.close()
        DirectCompositionCloseReason.WindowLost -> saveThen { state.close() }      // the Wayland connection is gone
        is DirectCompositionCloseReason.Failure -> saveThen { state.close() }      // reason.cause also went to exceptionHandler
    }
}) { App() }
```

- After `WindowLost` or `Failure` nothing is drawn any more and requests to the window do nothing. `runDirectCompositionWindow` then returns normally, with the reason in `result.closeReason`. Failures while the window opens are thrown.
- **Windows logoff, shutdown and restart** end the JVM as `SIGTERM` does, so shutdown hooks run. An app that installs its own `TERM` handler must end the JVM from it.

### Window icons and the shell's colour scheme

`systemTheme` is the colour scheme of apps, `shellTheme` that of the taskbar and Start, where the big icon is shown:

```kotlin
// iconBgra(side, dark) is the app's own: side x side straight-alpha BGRA
val darkShell = state.shellTheme == WindowSystemTheme.Dark
val darkApps = state.systemTheme == WindowSystemTheme.Dark
LaunchedEffect(darkShell, darkApps, state.dpiScale) {
    val small = (16 * state.dpiScale).roundToInt()
    val big = (32 * state.dpiScale).roundToInt()
    state.setIconBgra(iconBgra(small, darkApps), small, small, WindowIconSize.Small) // title bar
    state.setIconBgra(iconBgra(big, darkShell), big, big, WindowIconSize.Big)        // taskbar and Alt+Tab
}
```

- Without a size, `setIconBgra` sets both icons from one image.
- **Linux:** both themes are the XDG portal's colour scheme. A Wayland window has one icon, shown where the compositor supports `xdg-toplevel-icon-v1` (KDE Plasma does): `Small` leaves it alone, `Big` and `Both` replace it, and a non-square image is centred in a transparent square.

### Runtime requirements

- **Java 25+** with `--enable-native-access=ALL-UNNAMED`.
- **Exact versions:** Compose Multiplatform 1.13.0 and Skiko 0.156.1. The published metadata pins them strictly, so a dependency that needs another version fails resolution instead of failing at run time.
- **Classpath order:** `compose-dcomp-shims` before every Compose and Skiko jar, as above. Startup fails if any of the nine shims is shadowed. The shims omit the AWT-typed `PointerIcon(Cursor)`, `Clipboard.awtClipboard` and `ClipEntry.asAwtTransferable`.
- **Linux libraries:** glibc 2.35+ and libstdc++ from GCC 12+ (Ubuntu 22.04, Debian 12, or newer), plus `libwayland-client`, `libwayland-egl`, `libwayland-cursor`, `libxkbcommon`, `libEGL`, `libGLESv2` and `libdbus-1.so.3`. No X11. Without a D-Bus session or XDG portal, theme and double-click settings use defaults.
- **Native library:** use the one in the jar, or pass one from the same release with `-Dcompose.dcomp.native.path`. Another ABI version fails to load with `ABI mismatch: expected 6, got <n>`.
- **Window chrome:** native title bars on Windows and on Wayland compositors with server-side decorations (KDE, Sway, Hyprland). Elsewhere (GNOME) a Compose-drawn frame provides move, resize and the window menu; opt out with `autoClientSideDecorations = false`.
- **IME:** inline composition and candidate positioning through IMM32 on Windows and `zwp_text_input_v3` on Wayland (fcitx5, IBus).
- **ProGuard:** rules ship in each jar under `META-INF/proguard/`, but the Compose Gradle plugin does not read them from there; copy them into your configuration. R8 cannot process a classpath with shadowed classes, so it is not supported.

## Migrating from 0.4

0.5.0 removes some public API:

| 0.4 | 0.5 |
|---|---|
| `DirectCompositionConfig(title, darkTitleBar, alwaysOnTop, visibleOnStart)` | `DirectCompositionWindowState(initialTitle, initialDarkTitleBar, initialAlwaysOnTop, initialVisible)` |
| `DirectCompositionConfig(initialPlacement = p)` | `state.restorePlacement(p)` before `runDirectCompositionWindow` |
| `state.sizeDp` | `state.sizePx` divided by `state.dpiScale` |
| `state.composePresentCount`, `state.syncResizeCount` | `state.telemetry` |
| `state.capturePlacement()` | returns `null` when there is no placement yet |
| `telemetry.adapterName`, `telemetry.isWarpAdapter` | the same names on the state and the run result |
| `result.composePresentCount`, `result.syncResizeCount` | `result.telemetry` |
| `result.debugErrorCount`, `liveObjectCount`, `debugLayerActive`, `dxgiDebugAvailable` | `result.diagnostics`, only with `enableDebugLayer` |
| `recordFrameTimestamps`, `result.frameTimestampsNanos` | collect `telemetry.lastFrameNanos` in `onFramePresented` |
| `scope.hwnd` | `scope.nativeSurfaceHandle` |
| `scope.addOnGraphicsRecreatedListener { }` | `addGraphicsLifecycleListener(onBeforeRelease = { }, onAfterRecreate = { })` |
| `plane.attachCompositionVisual(ptr)` | `plane.attachDxgiSwapChain(ptr)` |
| `scope.createSyntheticUnderlay()`, `SyntheticUnderlaySurface` | removed; it was test content. Bring your own renderer |

Behaviour that changed:

- **Composition failures:** an exception that stops Compose's recomposer (thrown while composing or in an effect) now ends the window as `Failure`, and the default `onCloseRequest` closes it. In 0.4 it only went to `exceptionHandler`, and the window stayed open but frozen.
- **Startup:** application exceptions before `onReady` has returned are thrown from `runDirectCompositionWindow`, not sent to `exceptionHandler`.
- **`onFramePresented`:** once the window is running, an exception from it goes to `exceptionHandler` and the window continues. In 0.4 it ended the window as `Failure`.
- **`recreateGraphics()`:** called from an event handler or during a frame, it runs after that work ends. If it fails, the window ends as `Failure`; it no longer throws to the caller.
- **Argument checks:** `setMinMaxSizePx` throws if a non-zero maximum is below its minimum, and `restorePlacement` throws unless width and height are positive.
- **`CompositionPlane`** is sealed, so an app can no longer implement it, for example as a test fake.
- **`ClientSideWindowFrame`** follows only `state.darkTitleBar`. In 0.4 it was also dark whenever the system theme was.
- **Planes:** a plane shows nothing before its first bounds. Declare the content's size with `setContentSizePx`; without it Windows shows the content unscaled and Wayland cannot crop it. On Wayland the renderer must not create a `wp_viewport`, and `attachDxgiSwapChain` throws.
- **Clipboard:** setting a `ClipEntry` that is not plain text throws instead of clearing the clipboard. `setClipboardText` returns whether it succeeded.
- **Classpath:** startup checks all nine shims, and Compose and Skiko versions are strict.
- **Linux:** the prebuilt libraries need glibc 2.35 and libstdc++ from GCC 12.

## Benchmarks

Measured with version 0.2.0 and not repeated since. The cold-start figures include a class-preloading step that 0.5.0 no longer has.

### Windows 11 vs. Stock Compose Desktop (AWT)
*RTX 4090 @ 360 Hz, JDK 25, Compose Multiplatform 1.13.0, Skiko 0.156.1*

| Metric | `compose-dcomp` | Stock Compose (AWT) |
|---|---:|---:|
| **360 Hz VSync pacing** | **360.5 fps** (`2.1 ms` jitter) | 76.6 fps (`22.8 ms` jitter) |
| **Cold start** (JDK 25 AOT Cache) | **412 ms** | 488 ms |
| **Memory** (Working Set / Private, AOT) | **217 MB** / **256 MB** | 249 MB / 304 MB |
| **Static idle + 60 fps underlay** | **0 Compose fps**, 59 fps underlay | Not supported natively |
| **Minimal `jlink` JRE** | **46.1 MB** (no `java.desktop`) | 77.5 MB |
| **AWT / Swing classes loaded** | **0** | 703 |

### Linux Wayland vs. Stock Compose Desktop (AWT/XWayland)
*Steam Deck OLED (AMD RDNA2) @ 90 Hz, `kwin_wayland`, JDK 25 — `compose-dcomp` run with `DISPLAY` unset*

| Metric | `compose-dcomp` (Pure Wayland) | Stock Compose (XWayland) |
|---|---:|---:|
| **Runs with `DISPLAY` unset** | **Yes** | No (`HeadlessException`) |
| **90 Hz VSync pacing** (light / 60-row list) | **90.1 fps** / **76.1 fps** | 3.7 fps / 3.7 fps\* |
| **Cold start** (JDK 25 AOT Cache) | **439 ms** | 445 ms |
| **Idle memory** (RSS / PSS) | **286 MB** / **173 MB** | 287 MB / 172 MB |
| **Static idle + 60 fps underlay** | **0 Compose fps**, 57.5 fps underlay | Not supported natively |
| **Minimal `jlink` JRE** | **41.3 MiB** (no `java.desktop`) | 69.8 MiB |
| **AWT / Swing classes loaded** | **0** | 756 |

<sub>\* On `kwin_wayland` + XWayland, Stock Compose's frame clock ticked at 90 Hz while actual repaints were throttled to 3.7 fps (~267 ms).</sub>

## Building from Source

Both scripts build into `native/build/<x64|arm64>/`, which `:sample:run` and the harness use.

**Windows** *(JDK 25+, Visual Studio 2022+ C++ tools, CMake 3.24+)*
```powershell
pwsh -NoProfile -File scripts/build_native.ps1
.\gradlew.bat :shims:test :host:test :host:nativeSmokeTest
.\gradlew.bat :sample:run
```

**Linux** *(JDK 25+, GCC or Clang, CMake 3.24+, Ninja, `wayland-protocols` 1.37+ for window icons; `scripts/install_linux_deps.sh` installs the Ubuntu packages)*
```bash
./scripts/build_native_linux.sh
./gradlew :shims:test :host:test :host:nativeSmokeTest
./gradlew :sample:run
```

`:host:nativeSmokeTest` loads the library bundled in the host jar without a window, and checks that one with an older ABI is refused.

The harness opens real windows and rebuilds the native libraries first. It takes suite names or `all`:

- Windows: `scripts/run_harness_suite.ps1 -Suite all`
- Linux: `./scripts/run_harness_linux.sh all`
- Linux without a display: `./scripts/with_headless_sway.sh ./scripts/run_harness_linux.sh all`

`all` changes no user settings. Three opt-in suites check that `systemTheme` and `shellTheme` follow a live change of the desktop's colour scheme. Only one can run at a time.

- **Windows, `shelltheme`:** briefly changes `SystemUsesLightTheme`, so use a test machine or account. The old value is saved under `%LOCALAPPDATA%\compose-dcomp` first and restored afterwards, even after a killed run (by the script's `shelltheme-restore` step or the next run).
- **Windows, `shelltheme-settings`:** lets the Settings app make the change (English UI) and also restores the theme files and values Settings touches. It refuses to start while Settings is open.
- **Linux, `shelltheme` (KDE Plasma):** changes nothing in your account; it runs in a private D-Bus session with disposable home and XDG directories. It needs `unshare` with unprivileged user namespaces, `dbus-run-session`, `xdg-desktop-portal-kde` and `plasma-apply-colorscheme`.

## Repository Layout

- [`native/`](native/) — C++20 hosts for Win32/D3D12/DirectComposition and Wayland/EGL behind one C ABI, plus the unpublished `testkit` library.
- [`shims/`](shims/) — Zero-AWT replacements for nine CMP 1.13.0 classes and the `Dispatchers.Main` factory.
- [`host/`](host/) — Kotlin library: FFM bindings, Skiko surfaces, window session and public API.
- [`testkit/`](testkit/) — Synthetic plane content and window capture for the sample and harness; not published.
- [`sample/`](sample/) — Interactive demo with Compose controls over an animated underlay.
- [`harness/`](harness/) — Verification suites that run real windows on Windows and Wayland.
- [`consumer-check/`](consumer-check/) — Opens a window from the staged publications, the way an application would use them.
- [`build-logic/`](build-logic/) — Gradle conventions shared by all of the above.

For internals, see [DESIGN.md](DESIGN.md).

## Current Limitations

- **Platforms:** Windows 10/11 and Linux Wayland only (no X11 or macOS).
- **Single window:** one active window per JVM process; sequential windows are supported.
- **Not implemented:** OS accessibility trees (UIA / AT-SPI), drag-and-drop, and Snap Layouts on custom title bars.
- **Clipboard:** plain text only.
- **AWT helpers:** avoid `SwingPanel`, `toAwtImage()`, `EmbeddedFontFamily`, and `Key.toString()` / `KeyEvent.toString()`.

## License

Apache License 2.0 — see [LICENSE](LICENSE).
