# compose-dcomp design

This document records the decisions and invariants that are not obvious from the code. Versions: Compose Multiplatform 1.13.0, Skiko 0.156.1, kotlinx-coroutines 1.11.0, JDK 25.

## 1. Overview

One Kotlin library (`:host`) drives one of two native libraries through a shared C ABI (`native/include/dcomp_host.h`):

| | Windows (`dcomp_host.dll`) | Linux (`libdcomp_host.so`) |
|---|---|---|
| Window | Win32 | `xdg_toplevel` |
| Compose surface | D3D12 composition swapchain in a DirectComposition visual | EGL / GLES 3.0 window surface |
| Planes | `IDCompositionVisual2` | nested `wl_subsurface` |
| IME | IMM32 | `zwp_text_input_v3` |

There is one active window per process. The thread that calls `runDirectCompositionWindow` becomes the UI thread; every window, graphics, clipboard and Compose operation runs on it. `wake` is the only native call made from other threads; it is serialized with the destruction of the window.

## 2. Zero AWT

### 2.1 Shims

Compose Desktop reaches AWT from a few file-level classes on its ordinary code paths. `:shims` contains replacements with the same names and signatures, which win because the jar precedes the originals on the classpath. No agent, `--add-opens` or forked artifact is needed.

| Replaced class | Original jar | Why it is replaced |
|---|---|---|
| `androidx.compose.ui.Actuals_desktopKt` | ui | `RectManager` posts delayed work to the AWT event thread on first layout (CMP-10678), which also races with our UI thread |
| `androidx.compose.ui.platform.PlatformClipboard_desktopKt` | ui | created unconditionally by `RootNodeOwner` |
| `androidx.compose.ui.input.pointer.PointerIcon_desktopKt` | ui | icons wrap `java.awt.Cursor` |
| `androidx.compose.ui.text.intl.DesktopPlatformLocale_desktopKt` | ui-text | `isRtl` uses `java.awt.ComponentOrientation` |
| `androidx.compose.foundation.gestures.DesktopScrollable_desktopKt` | foundation | wheel steps are read from `MouseWheelEvent` |
| `androidx.compose.foundation.text.TextFieldKeyInput_desktopKt` | foundation | typed characters are recognized by the AWT event id |
| `androidx.compose.foundation.internal.ClipboardUtils_desktopKt` | foundation | clip entries are cast to `Transferable` |
| `androidx.compose.foundation.text.input.internal.selection.ClipboardPasteState` | foundation | queries AWT data flavors |
| `org.jetbrains.skiko.MainUIDispatcher_awtKt` | skiko-awt | returns the Swing dispatcher |

The shims fit exactly these versions. `:host` therefore publishes strict version constraints, and startup compares the code source of all nine classes with that of the shims jar.

They omit upstream members that have AWT types in their signature. Within Compose, only AWT-specific classes use those.

### 2.2 `Dispatchers.Main`

`Win32MainDispatcherFactory` outranks the Swing factory. Work dispatched while no window exists waits in FIFO order for the next one. When a window closes, the host detaches the dispatcher first and then drains it; leftover Main work returns to the front of that queue, while work owned by the window is cancelled.

The Main dispatcher deliberately does not implement `Delay`. Coroutines then uses its default timer and resumes through `dispatch`, so an application-scoped `delay` survives the gap between two windows.

### 2.3 Skiko

`org.jetbrains.skia.*` has no AWT dependency. Before creating a font resolver or scene, the host calls `registerSkikoComposeImplementation()`.

## 3. C ABI

`dcomp_host.h` is authoritative; the ABI version is 6 and is checked at load, before any other call. The seven structs are `DcompEvent` (64 bytes), `DcompWindowConfig` (56), `DcompWindowPlacement` (24), `DcompD3D12Handles` (56), `DcompGLHandles` (80), `DcompImeUpdate` (64) and `DcompImeState` (56). Native `static_assert`s check their sizes, and `DcompAbiTest` parses the header and compares every offset and function signature with the FFM bindings. When given a built library, it also resolves every export. `:host:nativeSmokeTest` loads the library from the packaged jar and checks that 0.3.0's ABI 4 library is refused with a version mismatch.

- Symbols inside the header's `#ifdef _WIN32` / `#else` blocks exist only in that platform's library. Everything else is exported by both, but three setters do nothing on one side: `dcomp_window_set_app_id` on Windows, and `dcomp_window_set_always_on_top` and `dcomp_window_set_dark_titlebar` on Wayland.
- Downcalls bind on first use, so startup does not generate stubs it does not need.
- Events are delivered synchronously on the UI thread. `RESIZED` arrives from inside the native resize, so the host can render the new size before returning. For key events, the callback returns whether the key was consumed.
- Input timestamps use one monotonic 64-bit millisecond clock per platform.

The library is loaded from `nativeLibraryPath`, then `-Dcompose.dcomp.native.path`, then the jar. The jar copy is extracted into a cache directory named after its hash and verified before each load.

## 4. Window session

`DirectCompositionWindow.kt` is the public API. Behind it, `WindowSession` owns a window from creation to teardown, `SceneInput` translates native events for the scene, and `HostPlatformContext` provides Compose's platform services and checks the shim order.

### 4.1 Loop and frames

Each turn pumps native events, runs queued mutations and due tasks, then draws a Compose frame, commits visuals only, or sleeps. A static window sleeps without presenting, even while an external plane animates.

A frame runs: due tasks, recomposition, layout, `prepare_backbuffer`, draw, flush, `present_and_commit`. Coroutines launched by that recomposition (`LaunchedEffect`) run right after the frame, or at the start of the next one if that comes first. This is the order of Compose's own window and of Android, and code relies on it: the content of a `BoxWithConstraints` or lazy list composes during layout, so an effect that ran earlier would find nothing to focus or scroll. The window's first composition is the exception, here and in Compose's own window: `ComposeScene.setContent` runs its effects itself, before any layout. The canvas is cleared to transparent, so underlay planes show wherever Compose draws nothing. With vsync, a frame waits for a DXGI frame-latency slot or a `wl_surface.frame` callback. If no slot arrives, a fallback frame is drawn after 60 ms on Windows (RDP, display off) and 1 s on Wayland (window not visible).

Telemetry is not snapshot state, so reading it in a composable cannot cause another frame.

### 4.2 Reentrancy

Native calls can deliver events, and event handlers can request native changes. Two rules keep this safe:

- Changes requested through the state or scope go through `UiWindowMutationQueue`. It runs them only when no scene dispatch, frame or resize is on the stack, and flushes at the end of each dispatch. A move started by a pointer press therefore still runs before the next event replaces the press serial Wayland requires.
- `RESIZED` never waits behind the queue when the session is idle; otherwise it is applied as soon as the current dispatch ends.

On Win32, dragging, resizing and menus run modal loops inside `DefWindowProc`. Gestures started by the app are posted, so the modal loop runs from the message pump rather than inside a mutation. During a modal loop a timer sends `WAKE` and frames are drawn from there.

### 4.3 Errors

- **While opening:** anything thrown before `onReady` has returned is thrown from `runDirectCompositionWindow`, without calling the handler.
- **Application exceptions** in event handlers and tasks go to the exception handler, and the window continues.
- **Host failures** (a frame, commit, resize, window request or device recovery that fails) and exceptions that stop the recomposer end the window. The first one is latched, native work stops at once, the exception handler sees it, and `onCloseRequest(Failure(cause))` is delivered even if the handler already closed the window.
- **A lost Wayland connection** (`DCOMP_ERR_DISCONNECTED`) takes the same path as `WindowLost`.

After either, the UI thread keeps running its tasks until the app calls `state.close()`, so the app can shut down on `Dispatchers.Main`. Then the window is torn down and `runDirectCompositionWindow` returns normally with the `closeReason`.

Whether native work may run is one flag that only the UI thread writes. Draws, commits, window requests and events check it there; other threads may read it, as the native handle getters do. Calls from other threads (clipboard, client rectangle, graphics recreation) run on the UI thread and return a fallback as soon as native work stops. No worker holds a lock that the UI thread waits for, because that deadlocks when a window message needs the UI thread.

On Windows, `WM_ENDSESSION` raises `SIGTERM` in the JVM, as AWT does, and keeps messages and tasks running until the JVM halts. Windows may end the process as soon as the message returns.

### 4.4 Input

- **One pointer source at a time.** Compose reads a pressed pointer that is missing from an event as released, and copies a wheel delta onto every pointer. So whichever of mouse and touch goes down first owns the scene until it is fully up, and the other is dropped, including the later release of a dropped button. Hover is handed over with an Exit before the first contact and an Enter after the last.
- **Dragging out of the window** keeps the buttons in the Exit event until their real release.
- **Touch ids** are shifted by one, because the mouse is pointer 0.
- **`POINTER_CANCEL`** forgets the mouse and every contact.
- **Wayland serials:** only presses the scene accepted are passed back (`dcomp_window_set_active_gesture`), so a dropped click cannot replace the serial of the touch that drags the title bar.
- **Escape** goes to the scene, then to back navigation, which closes popups and dialogs. An Escape that cancels a preedit or a dead-key sequence goes no further. Each window has its own `DefaultArchitectureComponentsOwner`, destroyed before the scene closes.

### 4.5 Teardown

The order is fixed and the same for every exit: stop native work, close the scene and recomposer (their `onDispose` stops producer threads), detach and drain the dispatcher, close planes, release Skia's surfaces and context, then destroy the native window. Leak reporting runs only with `enableDebugLayer`, and its count is null when the DXGI debug runtime is missing. The state object keeps its values and the last placement, so a second window opened with it starts where the first one closed.

## 5. Planes

An underlay is drawn behind the Compose surface and an overlay in front of it. Within a layer, a higher `zOrder` is in front, and equal values stack in creation order. `NativeUnderlayPlane` reports its slot's rectangle and clip during layout and punches a transparent hole with `BlendMode.Clear`.

**Invariant:** plane geometry and the Compose frame that punches the matching hole become visible together. A plane stays hidden until its first bounds are set.

### 5.1 Windows

```
IDCompositionTarget
└── root
    ├── underlay root ── plane visuals
    ├── Compose visual (premultiplied BGRA8 flip-model swapchain)
    └── overlay root ── plane visuals
```

Setters only change DirectComposition properties. One `Commit()` after `Present()` publishes them with the frame. With a known content size, the visual gets a scale-and-offset transform, and the clip is given in content pixels because the transform applies to it as well.

The window uses `WS_EX_NOREDIRECTIONBITMAP`, so there is no GDI surface that could flash while resizing.

### 5.2 Wayland

```
window wl_surface
└── container wl_subsurface   host-owned, transparent 1x1 buffer
    └── content wl_subsurface  renderer-owned, returned by nativeVisualHandle
```

- The renderer alone attaches buffers to the content surface and commits it. The host owns its `wp_viewport`, through which it scales and crops.
- The host hides a plane by unmapping the container, so it never touches the renderer's surface.
- Both subsurfaces are normally desynchronized, so the renderer presents at its own rate. A geometry change switches both to synchronized until the next window commit. If the renderer redraws inside `onBoundsPxChanged`, its new buffer lands in the same frame.
- A new size or crop is pending state of the content surface, so it shows only with the renderer's next commit. `onBoundsPxChanged` therefore also fires when only the clip changes, and a paused renderer must present again then.
- After a geometry change, the container is committed exactly once, right before the next window commit. Committing it on every change lets KWin (seen in the source of 6.3.6 to 6.6.0) put the content surface into one transaction twice; the transaction then waits for itself and the window freezes.
- The host damages the window over a plane's old and new area, because sway does not repaint what a hidden plane had covered.
- The declared content size must never exceed the attached buffer, which would be a fatal protocol error. A shrinking renderer lowers the size before presenting the smaller buffer; a growing one raises it afterwards.
- With fractional scales, plane edges round outward to logical pixels so the hole is always covered.

## 6. Windows graphics

### 6.1 Skia on D3D12

Skiko's public `DirectContext.makeDirect3D` and `BackendRenderTarget.makeDirect3D` are sufficient, so there is no custom JNI or Skia build. Three upstream problems, found with the D3D12 debug layer, are fixed without suppressing any message:

1. **Backbuffer state (id 538):** `flushAndSubmit` leaves the backbuffer in `RENDER_TARGET`, and Skia keeps tracking it that way. `present_and_commit` transitions it to `PRESENT`; `prepare_backbuffer` waits for the buffer's fence and transitions it back.
2. **Sample quality (id 614):** Skiko leaves an invalid sample quality for single-sampled targets. Skia receives a thin `ID3D12Device` proxy that sets it to 0 when creating pipeline states.
3. **Descriptor heaps (id 1315):** Skia requests the GPU handle of heaps that are not shader-visible. The proxy wraps those heaps and returns a null handle.

External renderers get the real device, never the proxy.

Skia holds references to the backbuffers until submitted work has finished. Before `ResizeBuffers`, the host therefore closes its surfaces and submits with `syncCpu = true`.

### 6.2 Device loss

Device removal is detected from the results of graphics calls and, while idle, through a fence event that every wait includes. Recovery calls `onBeforeRelease` listeners, abandons the Skia context, rebuilds the graphics stack and calls `onAfterRecreate`. From the second consecutive loss it uses WARP, and it gives up after three.

`D3D12CreateDevice` keeps failing for an adapter while any reference to its removed device survives. A renderer that does not release everything in `onBeforeRelease` therefore forces the window onto WARP. The native log names the adapter and error code.

### 6.3 Placement

Placement snapshots hold the normal rectangle even while the window is maximized, fullscreen or minimized, plus the current mode. Client bounds are in client-area coordinates. Maximized borderless windows are limited to the work area.

A fullscreen window covers the monitor it is on. Every move or resize the shell makes (Win+Shift+Arrow, a removed monitor) is changed in `WM_WINDOWPOSCHANGING` to the full rectangle of the monitor it lands on. Windows keeps the old size, so a window from a larger monitor can still overlap that one the most; the window's top left corner then decides. The rectangle the window returns to moves along when the window goes from one monitor to another. It stays as it is when a minimized window is restored and when the window's monitor was removed; in the second case Windows brings the window back on screen once fullscreen ends.

Size limits in dp become pixels again on every scale change, before Windows' suggested rectangle is applied, so that rectangle is held to the new display's limits.

## 7. Wayland backend

- **No X11:** `DirectContext.makeGL` in Skiko resolves functions through GLX. The host instead passes `eglGetProcAddress` to `GLAssembledInterface.createFromNativePointers` and `makeGLWithInterface`.
- **Event loop:** `wl_display_prepare_read` plus `poll` on the display, an `eventfd` for cross-thread wakes, and D-Bus. `eglSwapInterval(0)` keeps swaps from blocking it.
- **Protocols:** `xdg-shell`, `viewporter`, `fractional-scale-v1`, `cursor-shape-v1` (with `tablet-unstable-v2`), `xdg-decoration-unstable-v1`, `xdg-activation-v1`, `text-input-unstable-v3`, and `xdg-toplevel-icon-v1`, which needs `wayland-protocols` 1.37 at build time; `build_native_linux.sh` requires it.
- **Hide and show:** hiding destroys the `xdg_toplevel` role and showing creates a new one. Merely detaching the buffer leaves configures in flight that cannot be acknowledged safely.
- **First size:** a surface learns its scale only once it is shown, so until then the size and the limits use a guess from the outputs. With the real scale, the size asked for is resolved again and held to the limits for that scale. A configure that still repeats the size under the guess is ignored.
- **Scrolling:** wheels report notches. Touchpads set `DCOMP_WHEEL_FLAG_PRECISE` and report physical pixels. Applications get both as `scrollDelta` in notches, a touchpad's at 15 logical pixels each; the scroll config turns those back into pixels, which scroll 1:1 without animation.
- **Keys:** the virtual key is the key's unmodified keysym in the active layout. Only keypad keys follow NumLock.
- **D-Bus:** the connection is made synchronously at startup because libdbus has no asynchronous connect; the XDG portal queries for theme and double-click time are asynchronous. Reads and writes use zero timeouts and `POLLOUT`, so a stalled bus never blocks the window. The colour scheme is read with `Settings.Read`, which every portal version has. A change signal triggers a new read instead of being trusted, because the portal forwards the signals of all its backends. One read is in flight at a time; one that gets no reply is retried once.
- **Limits of the platform:** a client cannot position itself or stay on top, and compositors do not say whether a window is minimized.

## 8. IME

Every Compose text field arrives through `PlatformContext.startInputMethod`. `PlatformTextInputService` is not implemented.

- **Sessions:** each input session has a non-zero, increasing ID, stamped on state pushes and native updates. Kotlin drops updates that carry another ID. The purpose is fixed for a session.
- **Edits:** one native update is one atomic edit, applied in this order: clear the preedit, delete surrounding text, commit, set the new preedit, place its caret. Offsets are UTF-16 units.
- **The editor owns the text:** if the composition ends or the caret moves for any reason other than the IME, Kotlin finishes the composition as plain text and calls `dcomp_window_reset_ime`, which cancels without committing.
- **Surrounding text** is pushed on Wayland only. It is a bounded window around the selection without the preedit, and `FROM_IME` marks pushes caused by an IME edit.
- **Passwords:** the text of password fields is never read or exported. On Windows, IMM32 is dissociated for them.
- **Cursor rectangle:** physical client pixels; the Wayland side divides by the scale.

## 9. Startup

After `dcomp_global_init`, two warm-ups run beside scene creation on the UI thread: a native thread creates the D3D12 device and queue (Windows only), and a daemon thread loads Skiko and the system font collection.

## 10. Build and verification

- `build-logic/` holds the Gradle conventions: toolchain, host platform, shims-first runtime classpath and publishing. `gradle/libs.versions.toml` is the only place with versions. `consumer-check` is a separate build that uses both.
- `dcomp_testkit` contains the synthetic plane producer and the Windows capture helper. It uses only handles that any external renderer gets, and it is never published. On WARP, the queue does not run work for a window that is not shown yet, so the synthetic producer does its GPU work on its own thread, which waits until the window is visible. The UI thread waits for that thread only for a bounded time.
- `native.yml` builds and tests all four native libraries and is shared by CI and releases. Linux jobs run the harness in a headless sway session with software GLES, and check that the library needs nothing newer than glibc 2.35 and `GLIBCXX_3.4.30`. They compile with GCC 12 because GCC 13 headers reference newer libstdc++ symbols; linking libstdc++ statically would raise the glibc requirement instead.
- Windows CI runners build, load the library, and run the unit tests, `win_fullscreen_monitor_test`, which adds a simulated second monitor to a real window, and `win_synth_underlay_test`, which fails instead of skipping when `COMPOSE_DCOMP_REQUIRE_SYNTH_TEST=1`. The harness needs a desktop session and GPU, so it is run on a real machine with `scripts/run_harness_suite.ps1`.
