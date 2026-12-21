# compose-dcomp

A zero-AWT native window host for **Compose Multiplatform** on **Windows** (Win32 + DirectComposition + D3D12) and **Linux** (pure Wayland + EGL/GLES 3.0), built on Java 25 FFM.

It replaces AWT/Swing (and XWayland on Linux) so Compose renders directly onto compositor-managed GPU surfaces.

## Why use it

- **Hardware video & 3D underlays:** Host native surfaces (`libmpv`, WebView2, Vulkan/D3D12/EGL viewports) behind alpha-blended Compose UI, resized atomically in the same compositor frame.
- **High-refresh VSync & zero idle redraws:** Locks cleanly to 90–360 Hz displays and presents **0 Compose frames/s** when static, even while an underlay animates at 60 fps.
- **Flash-free startup & live resize:** Stays hidden until Frame 0 is ready and resizes synchronously with zero white flashes.
- **Zero `java.desktop` or X11:** Loads 0 AWT/Swing classes, runs on Linux with `DISPLAY` unset, and cuts minimal `jlink` runtimes by ~40% (41–46 MB).

> **When *not* to use it:** For standard desktop apps without video/3D underlays or high-refresh needs, stock Compose Desktop with a JDK 25 AOT Cache is simpler and nearly as fast to start. `compose-dcomp` trades simplicity for compositor control, pure Wayland, and `java.desktop`-free packaging.

## Quick Start

```kotlin
import dev.composedcomp.*

@OptIn(UnsafeNativeHandleApi::class)
fun main() {
    val state = DirectCompositionWindowState(initialTitle = "Hello Compose")

    runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(widthDp = 1280, heightDp = 720),
    ) {
        var underlay by remember { mutableStateOf<CompositionPlane?>(null) }

        DisposableEffect(Unit) {
            val plane = createPlane(CompositionPlaneLayer.Underlay)
            val synth = createSyntheticUnderlay(1280, 720)
            plane.attachDxgiSwapChain(synth.swapChainHandle)
            synth.renderFrame(0f)
            underlay = plane
            onDispose { synth.close(); plane.close() }
        }

        Box(Modifier.fillMaxSize()) {
            underlay?.let { NativeUnderlayPlane(it, Modifier.fillMaxSize()) }
            BasicText(
                text = "Compose UI over a hardware underlay",
                modifier = Modifier.align(Alignment.TopStart).padding(16.dp),
            )
        }
    }
}
```

### Runtime requirements

- **Java 25+** with `--enable-native-access=ALL-UNNAMED`
- **Classpath order:** Place `compose-dcomp-shims` **before** Compose Desktop (`ui-desktop`, `foundation-desktop`, `skiko-awt`) on the runtime classpath (see [`sample/build.gradle.kts`](sample/build.gradle.kts)). Startup fails fast if shadowed.
- **Platform support:** Prebuilt binaries ship for `windows-x64`, `windows-arm64`, `linux-x64`, and `linux-arm64`, plus bundled ProGuard/R8 rules.
- **Linux runtime libraries:** `libdcomp_host.so` links `libwayland-client`, `libwayland-egl`, `libwayland-cursor`, `libxkbcommon`, `libEGL`, `libGLESv2`, and **`libdbus-1.so.3`** (zero X11/GLX/XCB). `libdbus-1.so.3` is required at runtime to load the native host library; if no D-Bus session bus or XDG Desktop Portal is running, appearance and double-click settings fall back gracefully.
- **Window chrome:** Native title bars on Windows and SSD Wayland compositors (KDE, Sway, Hyprland); automatic Compose client-side frame (move, resize, window menu) on CSD-only compositors like GNOME/Mutter, or opt-out via `autoClientSideDecorations = false`.
- **CJK & IME input:** Native inline composition and candidate window positioning on Windows (`IMM32`) and Linux Wayland (`zwp_text_input_v3` for fcitx5/IBus) for both `BasicTextField(TextFieldState)` and legacy `TextField`.
- **Native ABI:** the host jar checks its native library's ABI version on load (ABI 5 since 0.4.0). Use the jar's bundled library, or one from the same release with `-Dcompose.dcomp.native.path`: an older one fails to load with `ABI mismatch: expected 5, got 4`.

### Window icons and the shell's colour scheme

Since 0.4.0 a window's small and big icons can be set apart, and `shellTheme` reports the scheme of the shell they're shown on, apart from the apps' `systemTheme`:

```kotlin
// In runDirectCompositionWindow's content. iconBgra(side, dark) is the app's own: side × side straight-alpha BGRA.
val darkShell = state.shellTheme == WindowSystemTheme.Dark // Windows: SystemUsesLightTheme (taskbar, Start)
val darkApps = state.systemTheme == WindowSystemTheme.Dark // Windows: AppsUseLightTheme; isSystemInDarkTheme() follows it
LaunchedEffect(darkShell, darkApps, state.dpiScale) {
    val small = (16 * state.dpiScale).roundToInt() // SM_CXSMICON
    val big = (32 * state.dpiScale).roundToInt() // SM_CXICON
    state.setIconBgra(iconBgra(small, darkApps), small, small, WindowIconSize.Small) // the title bar
    state.setIconBgra(iconBgra(big, darkShell), big, big, WindowIconSize.Big) // the taskbar button and Alt+Tab
}
```

- The three-argument `setIconBgra(pixels, width, height)` sets both icons from one image (`WindowIconSize.Both`), as before. An untyped callable reference to it is now ambiguous; give it its type: `val setter: (ByteArray, Int, Int) -> Unit = state::setIconBgra`.
- **Windows** sets the window's `ICON_SMALL` and `ICON_BIG` slots; the shell decides where each shows and scales it, so give each the size of its metric at the window's DPI.
- **Linux:** `shellTheme` is the portal's colour scheme, as `systemTheme` is. A Wayland toplevel has one icon, set through `xdg_toplevel_icon_v1` where the compositor offers it (KDE Plasma does) and the library was built with it (`wayland-protocols` 1.37 or later; `scripts/build_native_linux.sh` requires it): `Small` leaves it alone, `Big` and `Both` replace it, and a non-square image is centred in a transparent square.

## Benchmarks

### Windows 11 vs. Stock Compose Desktop (AWT)
*RTX 4090 @ 360 Hz, JDK 25, Compose Multiplatform 1.13.0, Skiko 0.156.1*

| Metric | `compose-dcomp` | Stock Compose (AWT) |
|---|---:|---:|
| **360 Hz VSync pacing** | **360.5 fps** (`2.1 ms` jitter) | 76.6 fps (`22.8 ms` jitter) |
| **Cold start** (default / JDK 25 AOT Cache) | **593 ms** / **412 ms** | 914 ms / 488 ms |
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
| **Cold start** (default / JDK 25 AOT Cache) | **1,016 ms** / **439 ms** | 1,416 ms / 445 ms |
| **Idle memory** (RSS / PSS) | **286 MB** / **173 MB** | 287 MB / 172 MB |
| **Static idle + 60 fps underlay** | **0 Compose fps**, 57.5 fps underlay | Not supported natively |
| **Minimal `jlink` JRE** | **41.3 MiB** (no `java.desktop`) | 69.8 MiB |
| **AWT / Swing classes loaded** | **0** | 756 |

<sub>\* On `kwin_wayland` + XWayland, Stock Compose's frame clock ticked at 90 Hz while actual repaints were throttled to 3.7 fps (~267 ms).</sub>

## Building from Source

**Windows** *(JDK 25+, Visual Studio 2022+ MSVC, CMake 3.24+)*
```powershell
pwsh -NoProfile -File scripts/build_native.ps1 -Config Release -Arch x64
.\gradlew.bat :shims:test :host:test
.\gradlew.bat :sample:run
```

**Linux Wayland** *(JDK 25+, Clang/GCC, CMake 3.24+, Ninja, `wayland-protocols` 1.37+ (for window icons), `libxkbcommon`, `libdbus-1-dev` / runtime `libdbus-1.so.3`, EGL/GLES dev headers)*
```bash
./scripts/build_native_linux.sh
./gradlew :shims:test :host:test
env -u DISPLAY ./gradlew :sample:run
```

`:host:nativeSmokeTest` (after building the native library) loads the host jar's bundled library without a window, checks its ABI-5 exports, and checks that 0.3.0's ABI-4 library fails with the version mismatch.

Run the automated verification harnesses with `scripts/run_harness_suite.ps1 -Suite all` (Windows) or `./scripts/run_harness_linux.sh linux` (Linux Wayland).

The opt-in `shelltheme` suite (`scripts/run_harness_suite.ps1 -Suite shelltheme`, or `./scripts/run_harness_linux.sh shelltheme` on KDE Plasma) checks that `shellTheme` and `systemTheme` follow a live change of the desktop's colour preference.
- **Windows: it changes `SystemUsesLightTheme` for a moment**, so run it on a test machine or account. It saves the value's type and data under `%LOCALAPPDATA%\compose-dcomp` before changing it and puts back what it saved; after a killed run, the script's `shelltheme-restore` step or the next run puts it back. It refuses to run while the value is anything but a `REG_DWORD` or unset. `-Suite shelltheme-settings` has Windows' Settings app make the change (UI Automation sets "Choose your default Windows mode", English UI) and also puts back what it saves of Settings' known side effects: the `Themes` key's `CurrentTheme`, `Themes\HighContrast`'s `Pre-High Contrast Scheme` and `Custom.theme` in `%LOCALAPPDATA%\Microsoft\Windows\Themes`, with `AppsUseLightTheme`, which Settings must leave alone. It reports any other change under that folder and leaves it. It refuses to start while Settings is open, and closes only the Settings it opened.
- **Linux: it changes nothing of the account.** The colour scheme switches in a session of its own: a private D-Bus session bus with its own xdg-desktop-portal and KDE backend, and disposable home and XDG directories, in a new private directory for each run under `$XDG_RUNTIME_DIR/compose-dcomp-shelltheme`, that start from a copy of `kdeglobals`. It needs `unshare` with unprivileged user namespaces, `dbus-run-session`, `xdg-desktop-portal-kde` and `plasma-apply-colorscheme`, and fails if the account's `kdeglobals`, `gtkrc`, `gtkrc-2.0`, `Trolltech.conf` or GTK settings change.

One theme run or restore at a time: a second one refuses to start while another holds the account's lock.

## Repository Layout

- [`native/`](native/) — C++20 native hosts (`dcomp_host.dll` for Win32/D3D12/DComp, `libdcomp_host.so` for Wayland/EGL) behind one C ABI.
- [`shims/`](shims/) — Minimal zero-AWT classpath shims and `Dispatchers.Main` factory for CMP 1.13.0.
- [`host/`](host/) — Kotlin JVM host library, Java 25 FFM bindings, Skiko surface management, and public Compose APIs.
- [`sample/`](sample/) — Interactive demo app with translucent Compose controls over a 60 fps synthetic underlay.
- [`harness/`](harness/) — Automated Windows and Linux Wayland verification suites.

For internals, Skiko seams, and protocol details, see [DESIGN.md](DESIGN.md).

## Current Limitations

- **Platforms:** Windows 10/11 and Linux Wayland only (no X11 or macOS).
- **Single window:** One active window per JVM process (sequential windows are supported).
- **Not yet implemented:** OS accessibility trees (UIA / AT-SPI), drag-and-drop, and custom Win32 `WM_NCHITTEST` Snap Layouts (borderless Windows apps can still initiate interactive move/resize/system-menu via `startWindowMove`, `startWindowResize`, and `showWindowMenu`).
- **Avoid AWT helpers:** In zero-AWT mode, avoid `SwingPanel`, `toAwtImage()`, `EmbeddedFontFamily`, and `Key.toString()` / `KeyEvent.toString()`.

## License

Apache License 2.0 — see [LICENSE](LICENSE).
