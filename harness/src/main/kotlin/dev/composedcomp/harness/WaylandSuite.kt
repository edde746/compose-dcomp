package dev.composedcomp.harness

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.composedcomp.ClientSideWindowFrame
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.FrameTelemetry
import dev.composedcomp.NativeUnderlayPlane
import dev.composedcomp.SyntheticUnderlaySurface
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.Win32PointerIcons
import dev.composedcomp.WindowIconSize
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.WindowPlacementSnapshot
import dev.composedcomp.WindowSystemTheme
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Direct FFM bridge to libdcomp_host.so's capture helper on Linux Wayland.
 * Uses zero X11, zero AWT, and zero Win32 APIs.
 */
private object WaylandTestBridge {
    private val linker = Linker.nativeLinker()

    private val dcompLookup: SymbolLookup by lazy {
        val prop = System.getProperty("compose.dcomp.native.path")
        val path = listOfNotNull(
            prop?.let { Path.of(it) },
            Path.of("native/build/libdcomp_host.so"),
            Path.of("../native/build/libdcomp_host.so"),
        ).first { Files.isRegularFile(it) }.toAbsolutePath()
        SymbolLookup.libraryLookup(path, Arena.global())
    }

    private val mhCaptureClient = linker.downcallHandle(
        dcompLookup.find("dcomp_capture_hwnd_client_bgra").orElseThrow(),
        FunctionDescriptor.of(
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        )
    )

    val capturesDir: Path = Path.of("harness/build/captures")

    fun captureClient(surfaceHandle: Long): CapturedFrame? = Arena.ofConfined().use { arena ->
        val outW = arena.allocate(ValueLayout.JAVA_INT)
        val outH = arena.allocate(ValueLayout.JAVA_INT)
        mhCaptureClient.invokeExact(surfaceHandle, MemorySegment.NULL, 0, outW, outH) as Int
        val w = outW.get(ValueLayout.JAVA_INT, 0L)
        val h = outH.get(ValueLayout.JAVA_INT, 0L)
        if (w <= 0 || h <= 0) return null

        val bytes = w * h * 4
        val buf = arena.allocate(bytes.toLong())
        val res = mhCaptureClient.invokeExact(surfaceHandle, buf, bytes, outW, outH) as Int
        if (res != 0) return null
        val arr = ByteArray(bytes)
        MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0L, arr, 0, bytes)
        CapturedFrame(w, h, arr)
    }

    fun trySpectacleScreenshot(outputPath: Path): Boolean {
        return try {
            Files.createDirectories(outputPath.parent)
            val pb = ProcessBuilder("spectacle", "-b", "-n", "-o", outputPath.toAbsolutePath().toString())
            pb.environment().remove("DISPLAY")
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val ok = proc.waitFor(10L, TimeUnit.SECONDS) && proc.exitValue() == 0 && Files.isRegularFile(outputPath) && Files.size(outputPath) > 0L
            ok
        } catch (_: Throwable) {
            false
        }
    }
}

internal fun runWaylandSuite() {
    val waylandDisplay = System.getenv("WAYLAND_DISPLAY")
    check(!waylandDisplay.isNullOrBlank()) {
        "WAYLAND_DISPLAY is not set; Linux Wayland harness requires a live Wayland compositor."
    }
    println("Wayland session detected: WAYLAND_DISPLAY=$waylandDisplay (DISPLAY will be stripped in subprocesses)")

    runL1LaunchZeroAwtAndVisual()
    runL2ResizeIdleAndPlanes()
    runL3DesktopHardeningAndStress()
    runL3WaylandRegressions()
    runL3PlezyFeaturesVerification()
    runL3IconSizes()
    runL3Portal()
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runL1LaunchZeroAwtAndVisual() {
    // L1-1: Full JDK with -Xlog:class+load, DISPLAY stripped (pure Wayland!), GL debug + leak check
    println("[L1-1] Running SampleApp on pure Wayland (DISPLAY unset) with GL Debug + -Xlog:class+load (35 frames)...")
    val r1 = runSubprocess(
        mainClass = "dev.composedcomp.sample.SampleAppKt",
        extraJvmArgs = listOf("-Xlog:class+load"),
        appArgs = listOf("--debug-layer", "--auto-exit-frames", "35"),
        stripDisplayEnv = true,
    )
    val summary1 = r1.output.lineSequence().lastOrNull { it.startsWith("RESULT_SUMMARY ") }
    println("  exitCode=${r1.exitCode} summary=$summary1")
    println("  desktop/AWT/Java2D/Swing/Datatransfer classes loaded: ${r1.awtClasses.size}")

    check(r1.exitCode == 0) { "L1-1 failed: exitCode=${r1.exitCode}\n${r1.output.takeLast(3000)}" }
    val presents1 = r1.summary["composePresents"]?.toLongOrNull() ?: 0L
    val underlay1 = r1.summary["underlayPresents"]?.toLongOrNull() ?: 0L
    val debugErrors1 = r1.summary["debugErrors"]?.toIntOrNull() ?: -1
    val liveObjects1 = r1.summary["liveObjects"]?.toIntOrNull() ?: -1
    val debugActive1 = r1.summary["debugLayerActive"] == "true"
    val dxgiDebug1 = r1.summary["dxgiDebug"] == "true"

    check(debugActive1) { "L1-1 failed: GL debug tracking did not activate" }
    check(dxgiDebug1) { "L1-1 failed: native live-object tracking unavailable" }
    check(presents1 >= 35L) { "L1-1 failed: expected >= 35 Compose presents, got $presents1" }
    check(underlay1 >= 1L) { "L1-1 failed: expected >= 1 underlay presents, got $underlay1" }
    check(debugErrors1 == 0) { "L1-1 failed: GL reported $debugErrors1 errors!\n${r1.output.takeLast(2000)}" }
    check(liveObjects1 == 0) { "L1-1 failed: reported $liveObjects1 leaked native objects!" }
    check(r1.awtClasses.isEmpty()) {
        "L1-1 failed: ${r1.awtClasses.size} AWT/Swing/Java2D classes loaded: ${r1.awtClasses.take(20)}"
    }
    println("  PASS: composePresents=$presents1, underlayPresents=$underlay1, debugErrors=0, liveObjects=0, awtClasses=0")

    // L1-2: Hard module-graph proof: exclude java.desktop & java.datatransfer via --limit-modules AND strip DISPLAY!
    println("[L1-2] Running SampleApp with --limit-modules java.base,java.logging,jdk.unsupported (NO java.desktop, DISPLAY unset)...")
    val r2 = runSubprocess(
        mainClass = "dev.composedcomp.sample.SampleAppKt",
        extraJvmArgs = listOf("--limit-modules", "java.base,java.logging,jdk.unsupported"),
        appArgs = listOf("--debug-layer", "--auto-exit-frames", "20"),
        stripDisplayEnv = true,
    )
    val summary2 = r2.output.lineSequence().lastOrNull { it.startsWith("RESULT_SUMMARY ") }
    println("  exitCode=${r2.exitCode} summary=$summary2")
    check(r2.exitCode == 0) { "L1-2 failed under --limit-modules:\n${r2.output.takeLast(3000)}" }
    val presents2 = r2.summary["composePresents"]?.toLongOrNull() ?: 0L
    val debugErrors2 = r2.summary["debugErrors"]?.toIntOrNull() ?: -1
    val liveObjects2 = r2.summary["liveObjects"]?.toIntOrNull() ?: -1
    check(presents2 >= 20L) { "L1-2 failed: expected >= 20 presents, got $presents2" }
    check(debugErrors2 == 0) { "L1-2 failed: debugErrors=$debugErrors2" }
    check(liveObjects2 == 0) { "L1-2 failed: liveObjects=$liveObjects2" }
    println("  PASS: ran cleanly on pure Wayland with java.desktop & java.datatransfer excluded!")

    // L1-3: Visual 2-plane Wayland capture (Compose EGL + wl_subsurface SHM underlay) + native handle proof
    println("[L1-3] Running visual 2-plane Wayland capture (Compose + wl_subsurface underlay) & native handle proof...")
    val underlayRectRef = AtomicReference<Rect?>(null)
    val capturedFrameRef = AtomicReference<CapturedFrame?>(null)
    val handlesOk = AtomicBoolean(false)
    val spectacleOk = AtomicBoolean(false)
    val winState = DirectCompositionWindowState(
        initialTitle = "compose-dcomp L1 Wayland Visual Proof",
        initialDarkTitleBar = true,
    )

    val runRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 960,
            heightDp = 600,
            darkTitleBar = true,
            enableDebugLayer = true,
            vsync = true,
        ),
        onCloseRequest = { winState.close() },
    ) {
        var planeState by remember { mutableStateOf<CompositionPlane?>(null) }
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }

        DisposableEffect(Unit) {
            val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val synth = createSyntheticUnderlay(480, 360)
            plane.attachDxgiSwapChain(synth.swapChainHandle)
            synth.renderFrame(0.6f)
            synthRef.set(synth)
            planeState = plane
            handlesOk.set(
                nativeDisplayHandle != 0L &&
                    nativeSurfaceHandle != 0L &&
                    hwnd == nativeSurfaceHandle &&
                    plane.nativeVisualHandle != 0L &&
                    d3d12DeviceHandle == 0L &&
                    d3d12CommandQueueHandle == 0L
            )
            onDispose {
                planeState = null
                synthRef.getAndSet(null)?.close()
                plane.close()
            }
        }

        LaunchedEffect(Unit) {
            try {
                delay(220L)
                synthRef.get()?.renderFrame(1.2f)
                delay(80L)
                val cap = WaylandTestBridge.captureClient(nativeSurfaceHandle)
                capturedFrameRef.set(cap)
                if (cap != null) {
                    PngWriter.writeBgraPng(
                        WaylandTestBridge.capturesDir.resolve("wl_m1_capture.png"),
                        cap.bgra,
                        cap.width,
                        cap.height,
                    )
                }
                val specPath = WaylandTestBridge.capturesDir.resolve("wl_spectacle.png")
                spectacleOk.set(WaylandTestBridge.trySpectacleScreenshot(specPath))
                delay(60L)
            } finally {
                windowState.close()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xF0121826), Color(0xF01D283E))))
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1.3f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .border(2.dp, Color(0xFF4FC3F7), RoundedCornerShape(10.dp))
                ) {
                    planeState?.let { p ->
                        NativeUnderlayPlane(
                            plane = p,
                            modifier = Modifier.fillMaxSize(),
                            punchTransparentHole = true,
                            onBoundsPxChanged = { r ->
                                underlayRectRef.set(r)
                                synthRef.get()?.resize(
                                    r.width.roundToInt().coerceAtLeast(1),
                                    r.height.roundToInt().coerceAtLeast(1),
                                )
                            },
                        )
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(14.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xB00B101C))
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        BasicText(
                            text = "Wayland 2-Plane Subsurface + EGL OSD",
                            style = TextStyle(color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xE8172033))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BasicText(
                        text = "Linux Wayland Zero-AWT Proof",
                        style = TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold),
                    )
                    BasicText(
                        text = "Adapter: ${windowState.adapterName}\nSize: ${windowState.sizePx.width}x${windowState.sizePx.height} @ ${(windowState.dpiScale * 100).roundToInt()}%",
                        style = TextStyle(color = Color(0xFFCFD8DC), fontSize = 13.sp),
                    )
                }
            }
        }
    }

    val cap = checkNotNull(capturedFrameRef.get()) { "L1-3 failed: Wayland capture returned null" }
    check(!cap.isUniformWhiteOrBlank()) { "L1-3 failed: captured frame (${cap.width}x${cap.height}) was blank/uniform!" }
    val uRect = checkNotNull(underlayRectRef.get()) { "L1-3 failed: underlay bounds never reported" }
    val greenHits = cap.countGreenBorderPixels(
        uRect.left.roundToInt(),
        uRect.top.roundToInt(),
        uRect.right.roundToInt(),
        uRect.bottom.roundToInt(),
    )
    println(
        "  capture=${cap.width}x${cap.height}, blank=${cap.isUniformWhiteOrBlank()}, " +
            "underlayGreenBorderPixels=$greenHits, handlesOk=${handlesOk.get()}, spectacle=${spectacleOk.get()}, " +
            "adapter=${runRes.adapterName}, debugErrors=${runRes.debugErrorCount}, liveObjects=${runRes.liveObjectCount}"
    )
    check(handlesOk.get()) { "L1-3 failed: native Wayland display/surface/subsurface handles invalid" }
    check(greenHits >= 50) { "L1-3 failed: expected synthetic underlay green border pixels >= 50, got $greenHits" }
    check(runRes.debugErrorCount == 0) { "L1-3 failed: debugErrorCount=${runRes.debugErrorCount}" }
    check(runRes.liveObjectCount == 0) { "L1-3 failed: liveObjectCount=${runRes.liveObjectCount}" }
    println("  PASS: 2-plane Wayland visual capture + native handles verified, 0 GL errors, 0 leaks!")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runL2ResizeIdleAndPlanes() {
    // L2-1: 60-step resize stress with per-step capture & underlay bounds sync
    println("[L2-1] Running 60-step Wayland resize stress with per-step capture & underlay sync...")
    val blankSteps = AtomicInteger(0)
    val desyncSteps = AtomicInteger(0)
    val capturedSteps = AtomicInteger(0)
    val underlayRectRef = AtomicReference<Rect?>(null)
    val winState = DirectCompositionWindowState(initialTitle = "compose-dcomp L2 Resize Stress")

    val resizeRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 640,
            heightDp = 440,
            enableDebugLayer = true,
            vsync = true,
        ),
        onCloseRequest = { winState.close() },
    ) {
        var planeState by remember { mutableStateOf<CompositionPlane?>(null) }
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }
        var stepNum by remember { mutableIntStateOf(0) }

        DisposableEffect(Unit) {
            val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val synth = createSyntheticUnderlay(320, 240)
            plane.attachDxgiSwapChain(synth.swapChainHandle)
            synth.renderFrame(0.3f)
            synthRef.set(synth)
            planeState = plane
            onDispose {
                planeState = null
                synthRef.getAndSet(null)?.close()
                plane.close()
            }
        }

        LaunchedEffect(Unit) {
            try {
                delay(150L)
                for (step in 1..60) {
                    stepNum = step
                    val w = 560 + step * 8
                    val h = 400 + step * 5
                    windowState.setClientBoundsPx(0, 0, w, h)
                    delay(24L)
                    synthRef.get()?.renderFrame(step * 0.08f)
                    delay(12L)
                    val cap = WaylandTestBridge.captureClient(nativeSurfaceHandle)
                    if (cap != null) {
                        capturedSteps.incrementAndGet()
                        if (cap.isUniformWhiteOrBlank()) {
                            blankSteps.incrementAndGet()
                        }
                        val r = underlayRectRef.get()
                        if (r != null) {
                            val hits = cap.countGreenBorderPixels(
                                r.left.roundToInt(),
                                r.top.roundToInt(),
                                r.right.roundToInt(),
                                r.bottom.roundToInt(),
                            )
                            if (hits < 20) {
                                desyncSteps.incrementAndGet()
                            }
                        }
                        if (step == 30 || step == 60) {
                            PngWriter.writeBgraPng(
                                WaylandTestBridge.capturesDir.resolve("wl_m2_resize_$step.png"),
                                cap.bgra,
                                cap.width,
                                cap.height,
                            )
                        }
                    }
                }
            } finally {
                windowState.close()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF0141B29))
                .padding(16.dp)
        ) {
            Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    modifier = Modifier
                        .weight(1.3f)
                        .fillMaxHeight()
                        .border(2.dp, Color(0xFF4FC3F7))
                ) {
                    planeState?.let { p ->
                        NativeUnderlayPlane(
                            plane = p,
                            modifier = Modifier.fillMaxSize(),
                            punchTransparentHole = true,
                            onBoundsPxChanged = { r ->
                                underlayRectRef.set(r)
                                synthRef.get()?.resize(
                                    r.width.roundToInt().coerceAtLeast(1),
                                    r.height.roundToInt().coerceAtLeast(1),
                                )
                            },
                        )
                    }
                    BasicText(
                        text = "Resize Step $stepNum / 60",
                        style = TextStyle(color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold),
                        modifier = Modifier.padding(12.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(0.7f)
                        .fillMaxHeight()
                        .background(Color(0xE0212C42))
                        .padding(12.dp)
                ) {
                    BasicText(
                        text = "${windowState.sizePx.width}x${windowState.sizePx.height}",
                        style = TextStyle(color = Color(0xFFE0F7FA), fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }
    }

    println(
        "  capturedSteps=${capturedSteps.get()}/60, syncResizes=${resizeRes.syncResizeCount}, " +
            "blankSteps=${blankSteps.get()}, desyncSteps=${desyncSteps.get()}, " +
            "debugErrors=${resizeRes.debugErrorCount}, liveObjects=${resizeRes.liveObjectCount}"
    )
    check(capturedSteps.get() >= 55) { "L2-1 failed: only captured ${capturedSteps.get()}/60 steps" }
    check(resizeRes.syncResizeCount >= 30L) { "L2-1 failed: expected >= 30 sync resizes, got ${resizeRes.syncResizeCount}" }
    check(blankSteps.get() == 0) { "L2-1 failed: ${blankSteps.get()} blank frames detected during resize!" }
    check(desyncSteps.get() == 0) { "L2-1 failed: ${desyncSteps.get()} underlay bounds desyncs detected!" }
    check(resizeRes.debugErrorCount == 0) { "L2-1 failed: debugErrorCount=${resizeRes.debugErrorCount}" }
    check(resizeRes.liveObjectCount == 0) { "L2-1 failed: liveObjectCount=${resizeRes.liveObjectCount}" }
    println("  PASS: 60-step Wayland resize had 0 blank frames, 0 underlay desyncs, 0 GL errors, 0 leaks!")

    // L2-2: VSync frame pacing + 0-redraw static idle while 60fps wl_subsurface underlay animates
    println("[L2-2] Running Wayland VSync pacing + 2.0s static-UI idle (0 Compose redraws while 60fps underlay runs)...")
    val animComposeCount = AtomicLong(0L)
    val idleComposeDelta = AtomicLong(-1L)
    val idleUnderlayDelta = AtomicLong(0L)
    val wakeComposeDelta = AtomicLong(0L)
    val idleState = DirectCompositionWindowState(initialTitle = "compose-dcomp L2 Idle & Pacing")

    val idleRes = runDirectCompositionWindow(
        state = idleState,
        config = DirectCompositionConfig(
            title = idleState.title,
            widthDp = 820,
            heightDp = 500,
            enableDebugLayer = true,
            vsync = true,
        ),
        recordFrameTimestamps = true,
        onCloseRequest = { idleState.close() },
    ) {
        var animateUi by remember { mutableStateOf(true) }
        var wakeNonce by remember { mutableIntStateOf(0) }
        var planeState by remember { mutableStateOf<CompositionPlane?>(null) }
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }

        DisposableEffect(Unit) {
            val running = AtomicBoolean(true)
            val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val synth = createSyntheticUnderlay(480, 320)
            plane.attachDxgiSwapChain(synth.swapChainHandle)
            synth.renderFrame(0f)
            synthRef.set(synth)
            planeState = plane

            val thread = Thread({
                val t0 = System.nanoTime()
                while (running.get()) {
                    val t = (System.nanoTime() - t0) / 1_000_000_000f
                    synthRef.get()?.renderFrame(t)
                    try {
                        Thread.sleep(16L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "wl-l2-underlay-60fps").apply {
                isDaemon = true
                start()
            }

            onDispose {
                running.set(false)
                thread.interrupt()
                thread.join(1000L)
                planeState = null
                synthRef.getAndSet(null)?.close()
                plane.close()
            }
        }

        LaunchedEffect(Unit) {
            try {
                // Phase 1: animated Compose UI
                delay(1200L)
                animComposeCount.set(windowState.composePresentCount)

                // Phase 2: switch Compose UI to static; allow 350ms settle, then measure 2.0s strictly idle window
                animateUi = false
                delay(350L)
                val cStart = windowState.composePresentCount
                val uStart = synthRef.get()?.presentCount ?: 0L
                delay(2000L)
                val cEnd = windowState.composePresentCount
                val uEnd = synthRef.get()?.presentCount ?: 0L
                idleComposeDelta.set(cEnd - cStart)
                idleUnderlayDelta.set(uEnd - uStart)

                // Phase 3: mutate Compose state -> must wake and present immediately
                wakeNonce++
                delay(250L)
                wakeComposeDelta.set(windowState.composePresentCount - cEnd)
            } finally {
                windowState.close()
            }
        }

        val pulse = if (animateUi) {
            rememberInfiniteTransition(label = "wl-pulse").animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(800, easing = LinearEasing), RepeatMode.Reverse),
                label = "p",
            ).value
        } else {
            0.5f
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF0121826))
                .padding(16.dp)
        ) {
            planeState?.let { p ->
                NativeUnderlayPlane(
                    plane = p,
                    modifier = Modifier.fillMaxSize(),
                    punchTransparentHole = true,
                    onBoundsPxChanged = { r ->
                        synthRef.get()?.resize(
                            r.width.roundToInt().coerceAtLeast(1),
                            r.height.roundToInt().coerceAtLeast(1),
                        )
                    },
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .background(Color(0xB80E1626).copy(alpha = 0.65f + 0.2f * pulse))
                    .padding(12.dp)
            ) {
                BasicText(
                    text = "anim=$animateUi wake=$wakeNonce pulse=${(pulse * 100).roundToInt()}",
                    style = TextStyle(color = Color.White, fontSize = 14.sp),
                )
            }
        }
    }

    println(
        "  animComposePresents=${animComposeCount.get()}, idleComposeDelta=${idleComposeDelta.get()} (in 2.0s), " +
            "idleUnderlayDelta=${idleUnderlayDelta.get()} (in 2.0s), wakeComposeDelta=${wakeComposeDelta.get()}, " +
            "debugErrors=${idleRes.debugErrorCount}, liveObjects=${idleRes.liveObjectCount}"
    )
    check(animComposeCount.get() >= 15L) { "L2-2 failed: expected >= 15 animated Compose presents, got ${animComposeCount.get()}" }
    check(idleComposeDelta.get() == 0L) {
        "L2-2 failed: expected 0 Compose presents during 2.0s static idle, got ${idleComposeDelta.get()}"
    }
    check(idleUnderlayDelta.get() >= 30L) {
        "L2-2 failed: expected >= 30 independent 60fps underlay presents during idle, got ${idleUnderlayDelta.get()}"
    }
    check(wakeComposeDelta.get() >= 1L) {
        "L2-2 failed: Compose did not wake immediately on state change (wakeDelta=${wakeComposeDelta.get()})"
    }
    check(idleRes.debugErrorCount == 0) { "L2-2 failed: debugErrorCount=${idleRes.debugErrorCount}" }
    check(idleRes.liveObjectCount == 0) { "L2-2 failed: liveObjectCount=${idleRes.liveObjectCount}" }
    println("  PASS: VSync pacing verified, 0 Compose redraws during 2.0s static idle while 60fps wl_subsurface animated, immediate wakeup!")

    // L2-3: Overlay plane + clip rect + visibility toggle + graphics context recreation (recreateGraphics)
    println("[L2-3] Running Wayland overlay plane, clip rect, visibility toggle & EGL/Skiko graphics recreation...")
    val beforeReleaseCalls = AtomicInteger(0)
    val afterRecreateCalls = AtomicInteger(0)
    val postRecreatePresents = AtomicLong(0L)
    val planeStateWin = DirectCompositionWindowState(initialTitle = "compose-dcomp L2 Planes & Recreate")

    val planeRes = runDirectCompositionWindow(
        state = planeStateWin,
        config = DirectCompositionConfig(
            title = planeStateWin.title,
            widthDp = 760,
            heightDp = 480,
            enableDebugLayer = true,
            vsync = true,
        ),
        onCloseRequest = { planeStateWin.close() },
    ) {
        var tick by remember { mutableIntStateOf(0) }
        val overlayRef = remember { AtomicReference<CompositionPlane?>(null) }
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }

        DisposableEffect(Unit) {
            val ov = createPlane(CompositionPlaneLayer.Overlay, zOrder = 10)
            val synth = createSyntheticUnderlay(240, 160)
            ov.attachDxgiSwapChain(synth.swapChainHandle)
            ov.setBounds(Rect(40f, 40f, 280f, 200f), Rect(40f, 40f, 200f, 160f))
            synth.renderFrame(0.5f)
            overlayRef.set(ov)
            synthRef.set(synth)

            val lifecycleHandle = addGraphicsLifecycleListener(
                onBeforeRelease = {
                    beforeReleaseCalls.incrementAndGet()
                    ov.attachDxgiSwapChain(0L)
                    synthRef.getAndSet(null)?.close()
                },
                onAfterRecreate = {
                    afterRecreateCalls.incrementAndGet()
                    val fresh = createSyntheticUnderlay(240, 160)
                    synthRef.set(fresh)
                    ov.attachDxgiSwapChain(fresh.swapChainHandle)
                    fresh.renderFrame(1.1f)
                },
            )
            onDispose {
                lifecycleHandle.close()
                synthRef.getAndSet(null)?.close()
                overlayRef.getAndSet(null)?.close()
            }
        }

        LaunchedEffect(Unit) {
            try {
                delay(120L)
                // Toggle visibility off and back on
                overlayRef.get()?.isVisible = false
                tick++
                delay(60L)
                overlayRef.get()?.isVisible = true
                tick++
                delay(60L)

                // Trigger full EGL + Skiko DirectContext recreation mid-flight
                val beforeCount = windowState.composePresentCount
                recreateGraphics(preferWarp = true)
                repeat(4) {
                    tick++
                    delay(40L)
                }
                postRecreatePresents.set(windowState.composePresentCount - beforeCount)
            } finally {
                windowState.close()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF0192236))
                .padding(24.dp)
        ) {
            BasicText(
                text = "Overlay + EGL Recreate Tick #$tick",
                style = TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold),
            )
        }
    }

    println(
        "  beforeRelease=${beforeReleaseCalls.get()}, afterRecreate=${afterRecreateCalls.get()}, " +
            "postRecreatePresents=${postRecreatePresents.get()}, debugErrors=${planeRes.debugErrorCount}, " +
            "liveObjects=${planeRes.liveObjectCount}"
    )
    check(beforeReleaseCalls.get() == 1 && afterRecreateCalls.get() == 1) {
        "L2-3 failed: expected graphics lifecycle callbacks (1, 1), got (${beforeReleaseCalls.get()}, ${afterRecreateCalls.get()})"
    }
    check(postRecreatePresents.get() >= 2L) {
        "L2-3 failed: expected >= 2 presents after recreateGraphics, got ${postRecreatePresents.get()}"
    }
    check(planeRes.debugErrorCount == 0) { "L2-3 failed: debugErrorCount=${planeRes.debugErrorCount}" }
    check(planeRes.liveObjectCount == 0) { "L2-3 failed: liveObjectCount=${planeRes.liveObjectCount}" }
    println("  PASS: overlay plane, clip rect, visibility toggle & full EGL/Skiko recreation verified, 0 errors, 0 leaks!")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runL3DesktopHardeningAndStress() {
    println("[L3-1] Running Wayland desktop hardening (Dispatchers.Main, clipboard, icon, placement, exception handler, 8-thread stress)...")

    val uiThreadId = Thread.currentThread().threadId()
    val mainDispatcherThreadId = AtomicLong(-1L)
    val clipboardRoundtrip = AtomicReference<String?>(null)
    val caughtDrawExceptions = AtomicInteger(0)
    val caughtCoroutineExceptions = AtomicInteger(0)
    val postExceptionPresents = AtomicLong(0L)
    val wrongThreadMutations = AtomicInteger(0)
    val stressCompleted = AtomicInteger(0)
    val rectCallbacks = AtomicInteger(0)
    val placementCaptured = AtomicBoolean(false)

    val state = DirectCompositionWindowState(
        initialTitle = "compose-dcomp L3 Initial",
        initialDarkTitleBar = true,
    )

    val runRes = runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(
            title = state.title,
            widthDp = 800,
            heightDp = 540,
            enableDebugLayer = true,
            vsync = true,
        ),
        exceptionHandler = DirectCompositionExceptionHandler { t ->
            when {
                t.message?.contains("DELIBERATE_L3_DRAW_EXCEPTION") == true -> caughtDrawExceptions.incrementAndGet()
                t.message?.contains("DELIBERATE_L3_COROUTINE_EXCEPTION") == true -> caughtCoroutineExceptions.incrementAndGet()
                else -> {
                    System.err.println("[L3-1] Unexpected exception: ${t.stackTraceToString()}")
                    wrongThreadMutations.incrementAndGet()
                }
            }
        },
        onCloseRequest = { state.close() },
    ) {
        var counter by remember { mutableIntStateOf(0) }
        val throwDrawNext = remember { AtomicBoolean(false) }
        var throwCoroutineOnce by remember { mutableStateOf(false) }

        if (throwCoroutineOnce) {
            LaunchedEffect("deliberate-coro-error") {
                throw IllegalStateException("DELIBERATE_L3_COROUTINE_EXCEPTION")
            }
        }

        LaunchedEffect(Unit) {
            try {
                // 1. Dispatchers.Main must execute on the single Wayland UI thread
                withContext(Dispatchers.Main) {
                    mainDispatcherThreadId.set(Thread.currentThread().threadId())
                }

                // 2. Title, min/max, icon (xdg_toplevel_icon_v1), placement roundtrip
                windowState.title = "compose-dcomp L3 Updated Title"
                windowState.setMinMaxSizePx(320, 240, 1920, 1200)
                val iconBgra = ByteArray(16 * 16 * 4) { idx ->
                    when (idx % 4) {
                        0 -> 0xF7.toByte()
                        1 -> 0xC3.toByte()
                        2 -> 0x4F.toByte()
                        else -> 0xFF.toByte()
                    }
                }
                windowState.setIconBgra(iconBgra, 16, 16)
                val snap = windowState.capturePlacement()
                placementCaptured.set(snap.width > 0 && snap.height > 0)
                windowState.placementMode = WindowPlacementMode.Maximized
                delay(120L)
                windowState.placementMode = WindowPlacementMode.Fullscreen
                delay(120L)
                windowState.restorePlacement(snap)
                delay(120L)

                // 3. Wayland clipboard self-roundtrip (wl_data_device / wl_data_source)
                val clipPayload = "compose-dcomp-wayland-clipboard-\u03BB-2026"
                setClipboardText(clipPayload)
                delay(40L)
                clipboardRoundtrip.set(getClipboardText())

                // 4. Uncaught draw-phase exception resilience: handler catches it AND loop keeps presenting!
                throwDrawNext.set(true)
                counter++
                delay(80L)
                val beforeEx = windowState.composePresentCount
                repeat(4) {
                    counter++
                    delay(40L)
                }
                postExceptionPresents.set(windowState.composePresentCount - beforeEx)

                // 5. 8-thread concurrent Compose state + RectManager stress test
                val latch = CountDownLatch(8)
                repeat(8) { tIdx ->
                    Thread({
                        try {
                            repeat(25) { step ->
                                runOnUiThread {
                                    if (Thread.currentThread().threadId() != uiThreadId) {
                                        wrongThreadMutations.incrementAndGet()
                                    }
                                    counter += (tIdx + step) and 1
                                    stressCompleted.incrementAndGet()
                                }
                                Thread.sleep(2L)
                            }
                        } finally {
                            latch.countDown()
                        }
                    }, "wl-stress-$tIdx").start()
                }
                withContext(Dispatchers.IO) {
                    latch.await(15L, TimeUnit.SECONDS)
                }
                delay(120L)

                // 6. Verify uncaught LaunchedEffect coroutine exception also routes to DirectCompositionExceptionHandler
                throwCoroutineOnce = true
                delay(80L)
            } finally {
                windowState.close()
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF0151C2C))
                .drawBehind {
                    if (throwDrawNext.getAndSet(false)) {
                        throw RuntimeException("DELIBERATE_L3_DRAW_EXCEPTION")
                    }
                }
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BasicText(
                text = "L3 Wayland Hardening Counter: $counter (rects=${rectCallbacks.get()})",
                style = TextStyle(color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height((48 + (counter % 32)).dp)
                    .background(Color(0xFF263859))
                    .pointerHoverIcon(PointerIcon.Hand)
                    .onLayoutRectChanged(debounceMillis = 8L) {
                        if (Thread.currentThread().threadId() != uiThreadId) {
                            wrongThreadMutations.incrementAndGet()
                        }
                        rectCallbacks.incrementAndGet()
                    }
                    .padding(12.dp)
            ) {
                BasicText(
                    text = "Dynamic RectManager target",
                    style = TextStyle(color = Color(0xFFE0F7FA), fontSize = 13.sp),
                )
            }
        }
    }

    println(
        "  mainDispOnUiThread=${mainDispatcherThreadId.get() == uiThreadId}, " +
            "clipboard='${clipboardRoundtrip.get()}', placementCaptured=${placementCaptured.get()}, " +
            "caughtDraw=${caughtDrawExceptions.get()}, caughtCoro=${caughtCoroutineExceptions.get()}, " +
            "postExceptionPresents=${postExceptionPresents.get()}, stressCompleted=${stressCompleted.get()}/200, " +
            "rectCallbacks=${rectCallbacks.get()}, wrongThreadMutations=${wrongThreadMutations.get()}, " +
            "debugErrors=${runRes.debugErrorCount}, liveObjects=${runRes.liveObjectCount}"
    )
    check(mainDispatcherThreadId.get() == uiThreadId) {
        "L3-1 failed: Dispatchers.Main ran on thread ${mainDispatcherThreadId.get()} instead of UI thread $uiThreadId"
    }
    check(placementCaptured.get()) { "L3-1 failed: capturePlacement returned invalid dimensions" }
    check(clipboardRoundtrip.get() == "compose-dcomp-wayland-clipboard-\u03BB-2026") {
        "L3-1 failed: Wayland clipboard roundtrip mismatch: '${clipboardRoundtrip.get()}'"
    }
    check(caughtDrawExceptions.get() >= 1) { "L3-1 failed: DirectCompositionExceptionHandler did not receive draw exception" }
    check(caughtCoroutineExceptions.get() >= 1) { "L3-1 failed: DirectCompositionExceptionHandler did not receive coroutine exception" }
    check(postExceptionPresents.get() >= 2L) {
        "L3-1 failed: render loop wedged after draw exception (postExceptionPresents=${postExceptionPresents.get()})"
    }
    check(stressCompleted.get() == 200) { "L3-1 failed: 8-thread stress only completed ${stressCompleted.get()}/200" }
    check(wrongThreadMutations.get() == 0) {
        "L3-1 failed: ${wrongThreadMutations.get()} wrong-thread violations detected!"
    }
    check(rectCallbacks.get() >= 1) { "L3-1 failed: RectManager onLayoutRectChanged never fired" }
    check(runRes.debugErrorCount == 0) { "L3-1 failed: debugErrorCount=${runRes.debugErrorCount}" }
    check(runRes.liveObjectCount == 0) { "L3-1 failed: liveObjectCount=${runRes.liveObjectCount}" }
    println("  PASS: Wayland desktop hardening, clipboard, exception resilience & 8-thread stress passed with 0 errors & 0 leaks!")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runL3WaylandRegressions() {
    println("[L3-2] Running Wayland regressions (Rect.Zero clip, concurrent renderFrame/close, foreign handle, non-square icon, multi-clipboard, yield() VSync)...")

    val clippedGreenHits = AtomicInteger(-1)
    val unclippedGreenHits = AtomicInteger(-1)
    val foreignRejected = AtomicBoolean(false)
    val clipFirst = AtomicReference<String?>(null)
    val clipSecond = AtomicReference<String?>(null)
    val yieldAnimFrames = AtomicLong(0L)
    val concurrentCycles = AtomicInteger(0)
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp L3-2 Wayland Regressions")

    val runRes = runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(
            title = state.title,
            widthDp = 760,
            heightDp = 480,
            appId = "dev.composedcomp.harness",
            enableDebugLayer = true,
            vsync = true,
        ),
        onCloseRequest = { state.close() },
    ) {
        var animateDuringYield by remember { mutableStateOf(false) }

        val pulse = if (animateDuringYield) {
            rememberInfiniteTransition(label = "l32-pulse").animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(400, easing = LinearEasing), RepeatMode.Reverse),
                label = "p",
            ).value
        } else {
            0.25f
        }

        LaunchedEffect(Unit) {
            try {
                delay(100L)

                // 1. Non-square icon (48x32) must pad to square without breaking the Wayland connection
                val nonSquareIcon = ByteArray(48 * 32 * 4) { idx ->
                    when (idx % 4) {
                        0 -> 0xE0.toByte()
                        1 -> 0x80.toByte()
                        2 -> 0x30.toByte()
                        else -> 0xC0.toByte()
                    }
                }
                windowState.setIconBgra(nonSquareIcon, 48, 32)
                delay(40L)

                // 2. Clipboard updated twice sequentially (proves offer-format map + cache invalidation)
                setClipboardText("clip-first-1")
                delay(30L)
                clipFirst.set(getClipboardText())
                setClipboardText("clip-second-\u03BB-2")
                delay(30L)
                clipSecond.set(getClipboardText())

                // 3. Plane clip = Rect.Zero must hide the underlay completely; restoring clip shows it
                val clipPlane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
                val clipSynth = createSyntheticUnderlay(320, 240)
                // Foreign pointer validation: arbitrary non-synth handle must fail cleanly with exception
                val rejected = try {
                    clipPlane.attachDxgiSwapChain(0x123456L)
                    false
                } catch (_: IllegalStateException) {
                    true
                }
                foreignRejected.set(rejected)

                clipPlane.attachDxgiSwapChain(clipSynth.swapChainHandle)
                clipPlane.setBounds(Rect(20f, 20f, 340f, 260f), clipPx = Rect.Zero)
                clipSynth.renderFrame(0.4f)
                delay(60L)
                val capHidden = WaylandTestBridge.captureClient(nativeSurfaceHandle)
                if (capHidden != null) {
                    clippedGreenHits.set(capHidden.countGreenBorderPixels(20, 20, 340, 260))
                }

                clipPlane.setBounds(Rect(20f, 20f, 340f, 260f), clipPx = Rect(20f, 20f, 340f, 260f))
                clipSynth.renderFrame(0.8f)
                delay(60L)
                val capVisible = WaylandTestBridge.captureClient(nativeSurfaceHandle)
                if (capVisible != null) {
                    unclippedGreenHits.set(capVisible.countGreenBorderPixels(20, 20, 340, 260))
                }
                clipSynth.close()
                clipPlane.close()

                // 4. Concurrent background renderFrame() while UI thread destroys plane & synth repeatedly
                repeat(8) { cycle ->
                    val p = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
                    val s = createSyntheticUnderlay(200, 150)
                    p.attachDxgiSwapChain(s.swapChainHandle)
                    p.setBounds(Rect(10f, 10f, 210f, 160f))
                    val stop = AtomicBoolean(false)
                    val t = Thread({
                        var f = 0.1f
                        while (!stop.get()) {
                            s.renderFrame(f)
                            f += 0.05f
                        }
                    }, "wl-race-$cycle").apply {
                        isDaemon = true
                        start()
                    }
                    delay(12L)
                    // Close plane FIRST while background producer thread is actively rendering!
                    p.close()
                    delay(6L)
                    stop.set(true)
                    t.join(1000L)
                    s.close()
                    concurrentCycles.incrementAndGet()
                }

                // 5. Continuous Dispatchers.Main yield() loop must NOT starve VSync animation frames
                animateDuringYield = true
                delay(50L)
                val framesBefore = windowState.composePresentCount
                withContext(Dispatchers.Main) {
                    val deadline = System.nanoTime() + 400_000_000L
                    while (System.nanoTime() < deadline) {
                        yield()
                    }
                }
                yieldAnimFrames.set(windowState.composePresentCount - framesBefore)
                animateDuringYield = false
            } finally {
                windowState.close()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0x00000000))
                .padding(16.dp)
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .background(Color(0xD0162238).copy(alpha = 0.7f + 0.25f * pulse))
                    .padding(12.dp)
            ) {
                BasicText(
                    text = "L3-2 Regressions pulse=${(pulse * 100).roundToInt()}",
                    style = TextStyle(color = Color.White, fontSize = 14.sp),
                )
            }
        }
    }

    println(
        "  clippedGreenHits=${clippedGreenHits.get()}, unclippedGreenHits=${unclippedGreenHits.get()}, " +
            "foreignRejected=${foreignRejected.get()}, clip1='${clipFirst.get()}', clip2='${clipSecond.get()}', " +
            "concurrentCycles=${concurrentCycles.get()}/8, yieldAnimFrames=${yieldAnimFrames.get()}, " +
            "debugErrors=${runRes.debugErrorCount}, liveObjects=${runRes.liveObjectCount}"
    )
    check(clippedGreenHits.get() == 0) {
        "L3-2 failed: Rect.Zero clipped plane still rendered ${clippedGreenHits.get()} green pixels!"
    }
    check(unclippedGreenHits.get() >= 50) {
        "L3-2 failed: unclipped plane expected >= 50 green pixels, got ${unclippedGreenHits.get()}"
    }
    check(foreignRejected.get()) { "L3-2 failed: foreign swapchain pointer was not rejected!" }
    check(clipFirst.get() == "clip-first-1" && clipSecond.get() == "clip-second-\u03BB-2") {
        "L3-2 failed: multi-clipboard mismatch ('${clipFirst.get()}', '${clipSecond.get()}')"
    }
    check(concurrentCycles.get() == 8) { "L3-2 failed: concurrent plane close/render cycles=${concurrentCycles.get()}/8" }
    check(yieldAnimFrames.get() >= 5L) {
        "L3-2 failed: continuous yield() starved VSync rendering (only ${yieldAnimFrames.get()} frames in 400ms)"
    }
    check(runRes.debugErrorCount == 0) { "L3-2 failed: debugErrorCount=${runRes.debugErrorCount}" }
    check(runRes.liveObjectCount == 0) { "L3-2 failed: liveObjectCount=${runRes.liveObjectCount}" }
    println("  PASS: All Wayland P1/P2/P3 regressions verified with 0 errors & 0 leaks!")
}

private data class WaylandObservedAppearance(
    val localDark: Boolean,
    val stateTheme: WindowSystemTheme,
    val localDoubleTapMs: Long,
    val stateDoubleClickMs: Long,
    val doubleClickSizePx: IntSize,
)

@OptIn(UnsafeNativeHandleApi::class, InternalComposeUiApi::class)
private fun runL3PlezyFeaturesVerification() {
    println("[L3-3] Event-driven verification: pre-window Main FIFO, Frame 1 initialPlacement size, contemporaneous appearance/dblclick, automatic CSD selection + confirmed-placement chrome & composition identity survival, separated drawn-frame vs bare-commit telemetry, sync UI sendKeyEvent, configure-driven remap + queued activation & minimized startup...")

    val uiThreadId = Thread.currentThread().threadId()
    val preWindowOrder = java.util.concurrent.CopyOnWriteArrayList<String>()
    val preWindowThreadId = AtomicLong(-1L)
    val preWindowFlushed = CompletableDeferred<Unit>()

    // Queue work on Dispatchers.Main BEFORE runDirectCompositionWindow starts (no Thread.sleep!)
    val preScope = CoroutineScope(Dispatchers.Main)
    preScope.launch {
        preWindowThreadId.set(Thread.currentThread().threadId())
        preWindowOrder.add("early-1")
    }
    preScope.launch {
        preWindowOrder.add("early-2")
        preWindowFlushed.complete(Unit)
    }
    check(preWindowOrder.isEmpty()) { "L3-3 failed: pre-window Dispatchers.Main work ran before attach: $preWindowOrder" }

    val firstFrameSize = AtomicReference<Pair<Int, Int>?>(null)
    val drawnCallbackCount = AtomicInteger(0)
    val observedAppearance = AtomicReference<WaylandObservedAppearance?>(null)
    val contentHeightAt840x520 = AtomicInteger(-1)
    val autoUsesCsd = AtomicBoolean(false)
    val observedIdentity = AtomicReference<Any?>(null)
    val contentMountCount = AtomicInteger(0)
    val unexpectedDisposeCount = AtomicInteger(0)
    val closingForTestEnd = AtomicBoolean(false)
    val injectedBackConsumed = AtomicBoolean(false)
    val injectedBackSeen = AtomicBoolean(false)
    val offThreadSendRejected = AtomicBoolean(false)
    val bareTelemetrySeparatedOk = AtomicBoolean(false)
    val bareCommitSummary = AtomicReference("")
    val identityPreservedAcrossTransitions = AtomicBoolean(false)
    val restoredNormalSizeAfterFullscreen = AtomicReference<Pair<Int, Int>?>(null)
    val postRemapPresentDelta = AtomicLong(0L)
    val wlImeFieldOk = AtomicBoolean(false)

    val state = DirectCompositionWindowState(
        initialTitle = "compose-dcomp L3-3 Plezy Features",
        initialDarkTitleBar = true,
    )

    val runRes = runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(
            title = state.title,
            widthDp = 640,
            heightDp = 400,
            initialPlacement = WindowPlacementSnapshot(0, 0, 840, 520, WindowPlacementMode.Normal),
            autoClientSideDecorations = true,
            enableDebugLayer = true,
            vsync = true,
        ),
        onFramePresented = { telemetry ->
            drawnCallbackCount.incrementAndGet()
            if (telemetry.composePresentCount == 1L) {
                firstFrameSize.compareAndSet(null, state.sizePx.width to state.sizePx.height)
            }
        },
        onCloseRequest = {
            closingForTestEnd.set(true)
            state.close()
        },
    ) {
        val focusRequester = remember { FocusRequester() }
        val focusedDeferred = remember { CompletableDeferred<Unit>() }
        val pwFocusRequester = remember { FocusRequester() }
        val pwFocusedDeferred = remember { CompletableDeferred<Unit>() }
        val pwFieldState = rememberTextFieldState("SecretPw!99")
        val imeFocusRequester = remember { FocusRequester() }
        val imeFocusedDeferred = remember { CompletableDeferred<Unit>() }
        val imeBlurredDeferred = remember { CompletableDeferred<Unit>() }
        val imeFieldState = rememberTextFieldState("")
        val settleTargetTick = remember {
            AtomicReference<Triple<Int, CompletableDeferred<Unit>, CompletableDeferred<Unit>>?>(null)
        }
        var tick by remember { mutableIntStateOf(0) }

        suspend fun awaitCommit(
            predicate: (FrameTelemetry) -> Boolean = { true },
            trigger: () -> Unit,
        ): FrameTelemetry {
            val deferred = CompletableDeferred<FrameTelemetry>()
            val reg = addOnFramePresentedListener { telemetry ->
                if (predicate(telemetry)) {
                    deferred.complete(telemetry)
                }
            }
            try {
                trigger()
                return withTimeout(5_000L) { deferred.await() }
            } finally {
                reg.close()
            }
        }

        // Enqueues a FIFO turn on Dispatchers.Main (never runs inline on UI thread like runOnUiThread).
        suspend fun awaitQueuedUiTurn() {
            withTimeout(5_000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    Dispatchers.Main.dispatch(EmptyCoroutineContext, kotlinx.coroutines.Runnable {
                        if (cont.isActive) cont.resume(Unit)
                    })
                }
            }
        }

        LaunchedEffect(Unit) {
            try {
                // 1. Pre-window Dispatchers.Main FIFO flush on real UI thread
                withTimeout(5_000L) { preWindowFlushed.await() }
                autoUsesCsd.set(windowState.usesClientSideDecorations)

                // 2. Focus target and verify synchronous UI-thread sendKeyEvent + off-thread rejection
                focusRequester.requestFocus()
                withTimeout(5_000L) { focusedDeferred.await() }
                val consumed = sendKeyEvent(KeyEvent(Key.Back, KeyEventType.KeyDown))
                injectedBackConsumed.set(consumed)
                sendKeyEvent(KeyEvent(Key.Back, KeyEventType.KeyUp))

                val rejected = withContext(Dispatchers.Default) {
                    try {
                        sendKeyEvent(KeyEvent(Key.Back, KeyEventType.KeyDown))
                        false
                    } catch (_: IllegalStateException) {
                        true
                    }
                }
                offThreadSendRejected.set(rejected)

                // 3. Host-level composition identity survival & saved normal size restoration across
                //    confirmed Normal -> Fullscreen -> Normal (no manual nested ClientSideWindowFrame!)
                val baselineIdentity = observedIdentity.get()
                windowState.placementMode = WindowPlacementMode.Fullscreen
                withTimeout(5_000L) {
                    snapshotFlow { windowState.confirmedPlacementMode to windowState.sizePx }
                        .first { (mode, sz) -> mode == WindowPlacementMode.Fullscreen && sz != IntSize(840, 520) }
                }
                val idInFullscreen = observedIdentity.get()

                windowState.placementMode = WindowPlacementMode.Normal
                val (_, restoredSz) = withTimeout(5_000L) {
                    snapshotFlow { windowState.confirmedPlacementMode to windowState.sizePx }
                        .first { (mode, sz) -> mode == WindowPlacementMode.Normal && sz == IntSize(840, 520) }
                }
                restoredNormalSizeAfterFullscreen.set(restoredSz.width to restoredSz.height)
                val idAfterExitFullscreen = observedIdentity.get()

                identityPreservedAcrossTransitions.set(
                    baselineIdentity != null &&
                        idInFullscreen === baselineIdentity &&
                        idAfterExitFullscreen === baselineIdentity &&
                        contentMountCount.get() == 1 &&
                        unexpectedDisposeCount.get() == 0
                )

                // 4. Separate drawn-frame telemetry vs static-UI bare parent commits:
                //    2 requestCommit() calls advance parentCommitCount & addOnFramePresentedListener,
                //    while composePresentCount, lastFrameNanos, and onFramePresented stay unchanged!
                val targetTick = tick + 1
                val recomposedTarget = CompletableDeferred<Unit>()
                val drawnTarget = CompletableDeferred<Unit>()
                settleTargetTick.set(Triple(targetTick, recomposedTarget, drawnTarget))
                val settled = awaitCommit(predicate = { drawnTarget.isCompleted }) {
                    tick = targetTick
                }
                settleTargetTick.set(null)

                val drawnBeforeBare = drawnCallbackCount.get()
                val baseCompose = settled.composePresentCount
                val baseFrameNs = settled.lastFrameNanos
                val baseCommit = settled.parentCommitCount

                val bare1 = awaitCommit { requestCommit() }
                val bare2 = awaitCommit { requestCommit() }
                val drawnAfterBare = drawnCallbackCount.get()
                bareCommitSummary.set(
                    "compose=($baseCompose,${bare1.composePresentCount},${bare2.composePresentCount}) " +
                        "commits=($baseCommit,${bare1.parentCommitCount},${bare2.parentCommitCount}) " +
                        "frameNsSame=${bare1.lastFrameNanos == baseFrameNs && bare2.lastFrameNanos == baseFrameNs} " +
                        "commitNsAdv=${bare2.lastCommitNanos >= bare1.lastCommitNanos && bare1.lastCommitNanos > 0L} " +
                        "drawnCb=($drawnBeforeBare->$drawnAfterBare)"
                )
                bareTelemetrySeparatedOk.set(
                    bare1.composePresentCount == baseCompose &&
                        bare2.composePresentCount == baseCompose &&
                        bare1.lastFrameNanos == baseFrameNs &&
                        bare2.lastFrameNanos == baseFrameNs &&
                        bare1.parentCommitCount == baseCommit + 1L &&
                        bare2.parentCommitCount == baseCommit + 2L &&
                        bare1.lastCommitNanos > 0L &&
                        bare2.lastCommitNanos >= bare1.lastCommitNanos &&
                        drawnAfterBare == drawnBeforeBare
                )

                // 5. Abandoned show clears pending activation token, then real configure-driven hide -> show remap
                windowState.isVisible = false
                awaitQueuedUiTurn()
                windowState.isVisible = true
                windowState.bringToFront(activationToken = "compose-dcomp-abandoned-token")
                windowState.isVisible = false
                awaitQueuedUiTurn()

                val beforeRemap = windowState.composePresentCount
                val postRemap = awaitCommit(predicate = { it.composePresentCount > beforeRemap }) {
                    windowState.isVisible = true
                    windowState.bringToFront(activationToken = "compose-dcomp-remap-token")
                }
                postRemapPresentDelta.set(postRemap.composePresentCount - beforeRemap)

                // 5b. Wayland zwp_text_input_v3 IME lifecycle: password field -> ordinary BasicTextField -> blur
                pwFocusRequester.requestFocus()
                withTimeout(5_000L) { pwFocusedDeferred.await() }
                awaitQueuedUiTurn()
                imeFocusRequester.requestFocus()
                withTimeout(5_000L) { imeFocusedDeferred.await() }
                imeFieldState.edit { append("日本語テスト") }
                awaitQueuedUiTurn()
                focusRequester.requestFocus()
                withTimeout(5_000L) { imeBlurredDeferred.await() }
                awaitQueuedUiTurn()
                wlImeFieldOk.set(
                    pwFieldState.text.toString() == "SecretPw!99" &&
                        imeFieldState.text.toString() == "日本語テスト"
                )
            } finally {
                closingForTestEnd.set(true)
                preScope.cancel()
                windowState.close()
            }
        }

        // Capture contemporaneous appearance & input metrics in a single composition pass
        val localDark = isSystemInDarkTheme()
        val localViewConfig = LocalViewConfiguration.current
        observedAppearance.set(
            WaylandObservedAppearance(
                localDark = localDark,
                stateTheme = windowState.systemTheme,
                localDoubleTapMs = localViewConfig.doubleTapTimeoutMillis,
                stateDoubleClickMs = windowState.doubleClickTimeoutMillis,
                doubleClickSizePx = windowState.doubleClickSizePx,
            )
        )

        val identityToken = remember { Any() }
        observedIdentity.set(identityToken)
        DisposableEffect(Unit) {
            contentMountCount.incrementAndGet()
            onDispose {
                if (!closingForTestEnd.get()) {
                    unexpectedDisposeCount.incrementAndGet()
                }
            }
        }

        val composedTick = tick
        SideEffect {
            settleTargetTick.get()?.let { (expected, recomposed, _) ->
                if (composedTick == expected) recomposed.complete(Unit)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coords ->
                    if (windowState.sizePx == IntSize(840, 520) && contentHeightAt840x520.get() < 0) {
                        contentHeightAt840x520.set(coords.size.height)
                    }
                }
                .background(Color(0xF0151C2C))
                .drawBehind {
                    settleTargetTick.get()?.let { (_, recomposed, drawn) ->
                        if (recomposed.isCompleted) drawn.complete(Unit)
                    }
                }
                .pointerHoverIcon(Win32PointerIcons.None)
                .focusRequester(focusRequester)
                .onFocusChanged { if (it.isFocused) focusedDeferred.complete(Unit) }
                .focusable()
                .onKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown && ev.key == Key.Back) {
                        injectedBackSeen.set(true)
                        return@onKeyEvent true
                    }
                    false
                }
                .padding(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BasicText(
                    text = "L3-3 tick=$tick dark=$localDark dbl=${windowState.doubleClickTimeoutMillis}ms size=${windowState.doubleClickSizePx}",
                    style = TextStyle(color = Color.White, fontSize = 14.sp),
                )
                BasicSecureTextField(
                    state = pwFieldState,
                    textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(pwFocusRequester)
                        .onFocusChanged { st ->
                            if (st.isFocused) pwFocusedDeferred.complete(Unit)
                        },
                )
                BasicTextField(
                    state = imeFieldState,
                    textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(imeFocusRequester)
                        .onFocusChanged { st ->
                            if (st.isFocused) {
                                imeFocusedDeferred.complete(Unit)
                            } else if (imeFocusedDeferred.isCompleted) {
                                imeBlurredDeferred.complete(Unit)
                            }
                        },
                )
            }
        }
    }

    // 6. Verify Wayland advisory minimize:
    //    - Minimized startup maps Frame 0 before requesting xdg_toplevel.set_minimized
    //    - Advisory minimize never falsely flips confirmedPlacementMode to Minimized or suppresses bare commits / draws
    //    - minimize -> Normal -> activate -> frame drawn works cleanly (both from minimized startup and runtime minimize)
    val minFirstFrameMapped = AtomicBoolean(false)
    val minFirstFrameDeferred = CompletableDeferred<Unit>()
    val minAdvisoryNotGatedOk = AtomicBoolean(false)
    val minRestoreDrawOk = AtomicBoolean(false)
    val minRuntimeCycleOk = AtomicBoolean(false)
    val minState = DirectCompositionWindowState(initialTitle = "compose-dcomp L3-3 Minimized Start")
    val minRes = runDirectCompositionWindow(
        state = minState,
        config = DirectCompositionConfig(
            title = minState.title,
            widthDp = 640,
            heightDp = 400,
            initialPlacement = WindowPlacementSnapshot(0, 0, 640, 400, WindowPlacementMode.Minimized),
            enableDebugLayer = true,
            vsync = true,
        ),
        onFramePresented = { telemetry ->
            if (telemetry.composePresentCount >= 1L) {
                minFirstFrameMapped.set(true)
                minFirstFrameDeferred.complete(Unit)
            }
        },
    ) {
        var minTick by remember { mutableIntStateOf(0) }

        suspend fun awaitMinCommit(
            predicate: (FrameTelemetry) -> Boolean = { true },
            trigger: () -> Unit,
        ): FrameTelemetry {
            val deferred = CompletableDeferred<FrameTelemetry>()
            val reg = addOnFramePresentedListener { telemetry ->
                if (predicate(telemetry)) deferred.complete(telemetry)
            }
            try {
                trigger()
                return withTimeout(5_000L) { deferred.await() }
            } finally {
                reg.close()
            }
        }

        LaunchedEffect(Unit) {
            try {
                // Startup already mapped Frame 0 then requested advisory xdg_toplevel.set_minimized
                withTimeout(5_000L) { minFirstFrameDeferred.await() }
                val startupConfirmedNormal = windowState.confirmedPlacementMode == WindowPlacementMode.Normal
                // Bare commit must NOT be suppressed while minimize is unconfirmed/advisory
                val commitBefore = windowState.telemetry.parentCommitCount
                val afterBareWhileMin = awaitMinCommit(predicate = { it.parentCommitCount > commitBefore }) {
                    requestCommit()
                }
                minAdvisoryNotGatedOk.set(
                    startupConfirmedNormal &&
                        afterBareWhileMin.parentCommitCount > commitBefore
                )

                // Restore path 1 (startup minimized -> Normal -> activate -> frame drawn)
                val presentsBeforeStartupRestore = windowState.composePresentCount
                windowState.placementMode = WindowPlacementMode.Normal
                withTimeout(5_000L) {
                    snapshotFlow {
                        windowState.placementMode to windowState.confirmedPlacementMode
                    }.first { (req, conf) ->
                        req == WindowPlacementMode.Normal && conf == WindowPlacementMode.Normal
                    }
                }
                val nativeCleared1 = windowState.capturePlacement().mode == WindowPlacementMode.Normal
                windowState.bringToFront()
                val afterStartupRestore = awaitMinCommit(predicate = { it.composePresentCount > presentsBeforeStartupRestore }) {
                    minTick++
                }
                minRestoreDrawOk.set(nativeCleared1 && afterStartupRestore.composePresentCount > presentsBeforeStartupRestore)

                // Restore path 2 (runtime minimize -> Normal -> activate -> frame drawn)
                windowState.placementMode = WindowPlacementMode.Minimized
                val runtimeStillNormalConfirmed = windowState.confirmedPlacementMode == WindowPlacementMode.Normal
                val runtimeNativeMin = windowState.capturePlacement().mode == WindowPlacementMode.Minimized
                val commitBefore2 = windowState.telemetry.parentCommitCount
                val bareWhileRuntimeMin = awaitMinCommit(predicate = { it.parentCommitCount > commitBefore2 }) {
                    requestCommit()
                }
                val presentsBeforeRuntimeRestore = windowState.composePresentCount
                windowState.placementMode = WindowPlacementMode.Normal
                withTimeout(5_000L) {
                    snapshotFlow {
                        windowState.placementMode to windowState.confirmedPlacementMode
                    }.first { (req, conf) ->
                        req == WindowPlacementMode.Normal && conf == WindowPlacementMode.Normal
                    }
                }
                val nativeCleared2 = windowState.capturePlacement().mode == WindowPlacementMode.Normal
                windowState.bringToFront()
                val afterRuntimeRestore = awaitMinCommit(predicate = { it.composePresentCount > presentsBeforeRuntimeRestore }) {
                    minTick++
                }
                minRuntimeCycleOk.set(
                    runtimeStillNormalConfirmed &&
                        runtimeNativeMin &&
                        bareWhileRuntimeMin.parentCommitCount > commitBefore2 &&
                        nativeCleared2 &&
                        afterRuntimeRestore.composePresentCount > presentsBeforeRuntimeRestore
                )
            } finally {
                windowState.close()
            }
        }

        Box(Modifier.fillMaxSize().background(Color(0xFF102030)).padding(16.dp)) {
            BasicText(
                text = "L3-3 minTick=$minTick mode=${windowState.placementMode}/${windowState.confirmedPlacementMode}",
                style = TextStyle(color = Color.White, fontSize = 14.sp),
            )
        }
    }

    // 7a. Startup first-frame callback throws on Wayland: must skip onReady, close/tear down cleanly,
    //     and surface the error without swallowing it into exceptionHandler.
    val wlStartupBoom = IllegalStateException("L3_STARTUP_FRAME0_BOOM")
    val wlStartupOnReadyCalled = AtomicBoolean(false)
    val wlStartupHandlerCalled = AtomicBoolean(false)
    var wlStartupCaught: Throwable? = null
    try {
        val st = DirectCompositionWindowState(initialTitle = "compose-dcomp L3-3 Startup Frame0 Throw")
        runDirectCompositionWindow(
            state = st,
            config = DirectCompositionConfig(
                title = st.title,
                widthDp = 420,
                heightDp = 280,
                visibleOnStart = true,
                enableDebugLayer = true,
                vsync = true,
            ),
            exceptionHandler = DirectCompositionExceptionHandler { wlStartupHandlerCalled.set(true) },
            onFramePresented = { throw wlStartupBoom },
            onReady = { wlStartupOnReadyCalled.set(true) },
        ) {
            Box(Modifier.fillMaxSize().background(Color(0xFF221A33)))
        }
    } catch (t: Throwable) {
        wlStartupCaught = t
    }
    val wlStartupThrowOk = (wlStartupCaught === wlStartupBoom) &&
        !wlStartupOnReadyCalled.get() &&
        !wlStartupHandlerCalled.get()

    // 7b. Nested show/hide/close AND hide-only unmap/remap regressions on Wayland:
    //     Case 1: start hidden, show in onReady, hide and close in first onFramePresented.
    //     Case 2: start hidden, show in onReady, hide-only in first onFramePresented -> verify
    //             state==false and surface actually unmapped (remap isVisible=true waits async on
    //             compositor xdg_surface.configure instead of drawing synchronously) -> Frame 2
    //             presents after real configure -> close cleanly with 0 leaks.
    val wlNestedFrameSeen = AtomicBoolean(false)
    val wlNestedVisibleAfterShow = AtomicBoolean(true)
    val wlNestedState = DirectCompositionWindowState(initialTitle = "compose-dcomp L3-3 Nested Show/Hide/Close")
    val wlNestedRes = runDirectCompositionWindow(
        state = wlNestedState,
        config = DirectCompositionConfig(
            title = wlNestedState.title,
            widthDp = 420,
            heightDp = 280,
            visibleOnStart = false,
            enableDebugLayer = true,
            vsync = true,
        ),
        onFramePresented = {
            if (wlNestedFrameSeen.compareAndSet(false, true)) {
                wlNestedState.isVisible = false
                wlNestedState.close()
            }
        },
        onReady = {
            wlNestedState.isVisible = true
            wlNestedVisibleAfterShow.set(wlNestedState.isVisible)
        },
    ) {
        Box(Modifier.fillMaxSize().background(Color(0xFF1A2233)))
    }
    val wlNestedCloseOk = wlNestedFrameSeen.get() &&
        !wlNestedVisibleAfterShow.get() &&
        wlNestedRes.debugErrorCount == 0 &&
        wlNestedRes.liveObjectCount == 0

    val wlHideOnlyVisibleAfterShow = AtomicBoolean(true)
    val wlHideOnlyPresentsAfterHide = AtomicLong(-1L)
    val wlHideOnlyPresentsSyncAfterRemap = AtomicLong(-1L)
    val wlHideOnlyRemapFrameSeen = AtomicBoolean(false)
    val wlHideOnlyState = DirectCompositionWindowState(initialTitle = "compose-dcomp L3-3 Nested Hide-Only Unmap/Remap")
    val wlHideOnlyRes = runDirectCompositionWindow(
        state = wlHideOnlyState,
        config = DirectCompositionConfig(
            title = wlHideOnlyState.title,
            widthDp = 420,
            heightDp = 280,
            visibleOnStart = false,
            enableDebugLayer = true,
            vsync = true,
        ),
        onFramePresented = { telemetry ->
            if (telemetry.composePresentCount == 1L) {
                wlHideOnlyState.isVisible = false
            } else if (telemetry.composePresentCount >= 2L) {
                wlHideOnlyRemapFrameSeen.set(true)
                wlHideOnlyState.close()
            }
        },
        onReady = {
            wlHideOnlyState.isVisible = true
            wlHideOnlyVisibleAfterShow.set(wlHideOnlyState.isVisible)
            wlHideOnlyPresentsAfterHide.set(wlHideOnlyState.composePresentCount)
            // Remap: if hide truly unmapped the surface (configured=false, awaiting_remap_configure=true),
            // this must NOT synchronously draw Frame 2; Frame 2 arrives asynchronously after compositor configure.
            wlHideOnlyState.isVisible = true
            wlHideOnlyPresentsSyncAfterRemap.set(wlHideOnlyState.composePresentCount)
        },
    ) {
        Box(Modifier.fillMaxSize().background(Color(0xFF1A2233)))
    }
    val wlHideOnlyRemapOk = !wlHideOnlyVisibleAfterShow.get() &&
        wlHideOnlyPresentsAfterHide.get() == 1L &&
        wlHideOnlyPresentsSyncAfterRemap.get() == 1L &&
        wlHideOnlyRemapFrameSeen.get() &&
        wlHideOnlyRes.composePresentCount >= 2L &&
        wlHideOnlyRes.debugErrorCount == 0 &&
        wlHideOnlyRes.liveObjectCount == 0
    val wlNestedOk = wlNestedCloseOk && wlHideOnlyRemapOk

    val appearance = checkNotNull(observedAppearance.get()) { "L3-3 failed: composition never recorded appearance" }
    val autoCsdLayoutOk = if (autoUsesCsd.get()) {
        contentHeightAt840x520.get() in 1 until 520
    } else {
        contentHeightAt840x520.get() == 520
    }

    println(
        "  preWindowMainOnUi=${preWindowThreadId.get() == uiThreadId} order=$preWindowOrder, " +
            "firstFrameSize=${firstFrameSize.get()}, appearance=$appearance, " +
            "autoCsd=(usesCsd=${autoUsesCsd.get()}, contentH=${contentHeightAt840x520.get()}, ok=$autoCsdLayoutOk), " +
            "identityPreserved=${identityPreservedAcrossTransitions.get()} (mounts=${contentMountCount.get()}, disposes=${unexpectedDisposeCount.get()}, restoredNormal=${restoredNormalSizeAfterFullscreen.get()}), " +
            "bareTelemetry=(${bareCommitSummary.get()}, ok=${bareTelemetrySeparatedOk.get()}), " +
            "syncSendKey=(consumed=${injectedBackConsumed.get()}, seen=${injectedBackSeen.get()}, offThreadRejected=${offThreadSendRejected.get()}), " +
            "postRemapDelta=${postRemapPresentDelta.get()}, wlImeOk=${wlImeFieldOk.get()}, " +
            "minCycle=(mapped=${minFirstFrameMapped.get()}, advisoryNotGated=${minAdvisoryNotGatedOk.get()}, startupRestoreDraw=${minRestoreDrawOk.get()}, runtimeCycle=${minRuntimeCycleOk.get()}, minPresents=${minRes.composePresentCount}), " +
            "startupFail=$wlStartupThrowOk, " +
            "nestedHideClose=(closeOk=$wlNestedCloseOk, hideOnlyRemapOk=$wlHideOnlyRemapOk, syncAfterRemap=${wlHideOnlyPresentsSyncAfterRemap.get()}, finalPresents=${wlHideOnlyRes.composePresentCount}, ok=$wlNestedOk), " +
            "debugErrors=${runRes.debugErrorCount + minRes.debugErrorCount + wlNestedRes.debugErrorCount + wlHideOnlyRes.debugErrorCount}, liveObjects=${runRes.liveObjectCount + minRes.liveObjectCount + wlNestedRes.liveObjectCount + wlHideOnlyRes.liveObjectCount}"
    )
    check(preWindowThreadId.get() == uiThreadId && preWindowOrder.toList() == listOf("early-1", "early-2")) {
        "L3-3 failed: pre-window Dispatchers.Main did not flush FIFO onto UI thread ($preWindowOrder, tid=${preWindowThreadId.get()} vs $uiThreadId)"
    }
    check(firstFrameSize.get() == (840 to 520)) {
        "L3-3 failed: first visible frame buffer size was ${firstFrameSize.get()}, expected 840x520 from initialPlacement"
    }
    check(appearance.localDark == (appearance.stateTheme == WindowSystemTheme.Dark)) {
        "L3-3 failed: contemporaneous isSystemInDarkTheme() (${appearance.localDark}) != state.systemTheme (${appearance.stateTheme})"
    }
    check(appearance.stateDoubleClickMs in 100L..2000L && appearance.localDoubleTapMs == appearance.stateDoubleClickMs) {
        "L3-3 failed: contemporaneous doubleClickTimeout mismatch ($appearance)"
    }
    check(appearance.doubleClickSizePx.width > 0 && appearance.doubleClickSizePx.height > 0) {
        "L3-3 failed: invalid doubleClickSizePx=${appearance.doubleClickSizePx}"
    }
    check(autoCsdLayoutOk) {
        "L3-3 failed: automatic CSD/SSD layout mismatch (usesCsd=${autoUsesCsd.get()}, contentH=${contentHeightAt840x520.get()})"
    }
    check(identityPreservedAcrossTransitions.get() && restoredNormalSizeAfterFullscreen.get() == (840 to 520)) {
        "L3-3 failed: host composition identity or restored normal size failed across fullscreen transitions"
    }
    check(bareTelemetrySeparatedOk.get()) {
        "L3-3 failed: bare parent commit telemetry was not cleanly separated from drawn Compose frames (${bareCommitSummary.get()})"
    }
    check(injectedBackConsumed.get() && injectedBackSeen.get() && offThreadSendRejected.get()) {
        "L3-3 failed: synchronous UI-thread sendKeyEvent contract failed"
    }
    check(postRemapPresentDelta.get() >= 1L) {
        "L3-3 failed: configure-driven hide->show remap did not present a new frame ($postRemapPresentDelta)"
    }
    check(wlImeFieldOk.get()) {
        "L3-3 failed: Wayland zwp_text_input_v3 BasicTextField CJK lifecycle check failed"
    }
    check(minFirstFrameMapped.get() && minAdvisoryNotGatedOk.get() && minRestoreDrawOk.get() && minRuntimeCycleOk.get()) {
        "L3-3 failed: Wayland advisory minimize -> Normal -> activate -> present cycle failed " +
            "(mapped=${minFirstFrameMapped.get()}, advisoryNotGated=${minAdvisoryNotGatedOk.get()}, startupRestoreDraw=${minRestoreDrawOk.get()}, runtimeCycle=${minRuntimeCycleOk.get()})"
    }
    check(wlStartupThrowOk) {
        "L3-3 failed: startup Frame 0 callback throw did not skip onReady and propagate cleanly " +
            "(caught=$wlStartupCaught, onReady=${wlStartupOnReadyCalled.get()}, handler=${wlStartupHandlerCalled.get()})"
    }
    check(wlNestedOk) {
        "L3-3 failed: nested show/hide/close or hide-only unmap/remap failed " +
            "(closeOk=$wlNestedCloseOk, hideOnlyRemapOk=$wlHideOnlyRemapOk, visAfterHide=${wlHideOnlyVisibleAfterShow.get()}, " +
            "afterHide=${wlHideOnlyPresentsAfterHide.get()}, syncAfterRemap=${wlHideOnlyPresentsSyncAfterRemap.get()}, final=${wlHideOnlyRes.composePresentCount})"
    }
    check(runRes.debugErrorCount == 0 && minRes.debugErrorCount == 0 && wlNestedRes.debugErrorCount == 0 && wlHideOnlyRes.debugErrorCount == 0) {
        "L3-3 failed: debugErrorCount=${runRes.debugErrorCount}/${minRes.debugErrorCount}/${wlNestedRes.debugErrorCount}/${wlHideOnlyRes.debugErrorCount}"
    }
    check(runRes.liveObjectCount == 0 && minRes.liveObjectCount == 0 && wlNestedRes.liveObjectCount == 0 && wlHideOnlyRes.liveObjectCount == 0) {
        "L3-3 failed: liveObjectCount=${runRes.liveObjectCount}/${minRes.liveObjectCount}/${wlNestedRes.liveObjectCount}/${wlHideOnlyRes.liveObjectCount}"
    }
    println("  PASS: All Wayland Plezy behavioral checks passed with 0 errors & 0 leaks!")
}

private const val ICON_PROBE_MARK = "ICON_PROBE_MARK"

private fun probeIcon(width: Int, height: Int, shade: Int) =
    ByteArray(width * height * 4) { if (it % 4 == 3) 0xFF.toByte() else shade.toByte() }

/** What [runL3IconSizes] expects of each of [runWaylandIconProbe]'s steps on a compositor with the icon protocol. */
private class IconStep(val label: String, val replaces: Boolean, val destroysOld: Boolean, val bufferSide: Int, val set: (DirectCompositionWindowState) -> Unit)

private val iconProbeSteps = listOf(
    IconStep("three-argument", replaces = true, destroysOld = false, bufferSide = 32) { it.setIconBgra(probeIcon(32, 32, 0x40), 32, 32) },
    IconStep("small", replaces = false, destroysOld = false, bufferSide = 0) { it.setIconBgra(probeIcon(16, 16, 0x80), 16, 16, WindowIconSize.Small) },
    IconStep("big", replaces = true, destroysOld = true, bufferSide = 32) { it.setIconBgra(probeIcon(32, 32, 0xC0), 32, 32, WindowIconSize.Big) },
    // Non-square: padded into a square buffer, as xdg_toplevel_icon_v1 takes square ones only.
    IconStep("both", replaces = true, destroysOld = true, bufferSide = 48) { it.setIconBgra(probeIcon(48, 32, 0xE0), 48, 32, WindowIconSize.Both) },
)

/**
 * `wayland-icon-probe`, [runL3IconSizes]'s child (run with `WAYLAND_DEBUG=client`): sets the icon once per
 * [iconProbeSteps] step, each followed by a marker line on stderr, where libwayland writes the requests.
 */
internal fun runWaylandIconProbe() {
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp icon sizes")
    runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(title = state.title, widthDp = 320, heightDp = 240),
        onCloseRequest = { state.close() },
    ) {
        Box(Modifier.fillMaxSize().background(Color(0xFF203040)))
        LaunchedEffect(Unit) {
            try {
                delay(300L)
                System.err.println("$ICON_PROBE_MARK begin")
                for (step in iconProbeSteps) {
                    step.set(state)
                    delay(150L)
                    System.err.println("$ICON_PROBE_MARK ${step.label}")
                }
            } finally {
                state.close()
            }
        }
    }
}

/**
 * L3-4: `setIconBgra`'s sizes on a Wayland toplevel, read from the requests the client sends: a child JVM runs
 * [runWaylandIconProbe] with `WAYLAND_DEBUG=client`. Once the client has bound `xdg_toplevel_icon_manager_v1`, the
 * three-argument call, [WindowIconSize.Big] and [WindowIconSize.Both] each set a new `xdg_toplevel_icon_v1` (destroying
 * the one before) from a square buffer, padded when the image isn't square, and [WindowIconSize.Small] sends nothing;
 * unbound, no call sends anything.
 *
 * The trace tells the compositor's advertising the protocol (`wl_registry.global`) from the client's binding it
 * (`wl_registry.bind`). A library built without the protocol (wayland-protocols older than 1.37, which
 * native/CMakeLists.txt allows unless DCOMP_REQUIRE_XDG_TOPLEVEL_ICON is on) never binds it; one built with it (its
 * binary names the interface) must bind it wherever it is advertised, which scripts/build_native_linux.sh's
 * configuration, the one this suite runs, requires.
 */
private fun runL3IconSizes() {
    println("[L3-4] Checking setIconBgra's sizes against the xdg_toplevel_icon_v1 requests the client sends (WAYLAND_DEBUG=client)...")
    val r = runSubprocess(
        mainClass = "dev.composedcomp.harness.HarnessMainKt",
        extraJvmArgs = emptyList(),
        appArgs = listOf("wayland-icon-probe"),
        stripDisplayEnv = true,
        extraEnv = mapOf("WAYLAND_DEBUG" to "client"),
    )
    check(r.exitCode == 0) { "L3-4 failed: the probe exited ${r.exitCode}\n${r.output.takeLast(3000)}" }
    val id = """[@#]\d+"""
    val advertised = Regex("""wl_registry$id\.global\(\d+, "xdg_toplevel_icon_manager_v1", \d+\)""").containsMatchIn(r.output)
    val bound = Regex("""wl_registry$id\.bind\(\d+, "xdg_toplevel_icon_manager_v1", \d+, """).containsMatchIn(r.output)
    val built = nativeLibraryNames("xdg_toplevel_icon_manager_v1")
    println("  xdg_toplevel_icon_manager_v1: advertised=$advertised, built in=$built, bound=$bound")
    check(!bound || (advertised && built)) { "L3-4 failed: the client bound xdg_toplevel_icon_manager_v1 (advertised=$advertised, built in=$built)" }
    check(!(advertised && built) || bound) {
        "L3-4 failed: the compositor advertises xdg_toplevel_icon_manager_v1 and the library is built with it, but the client didn't bind it"
    }
    val marker = Regex("""$ICON_PROBE_MARK (\S+)""")
    val stepLines = LinkedHashMap<String, List<String>>()
    var lines: MutableList<String>? = null
    for (line in r.output.lineSequence()) {
        val label = marker.find(line)?.groupValues?.get(1)
        when {
            label == "begin" -> lines = mutableListOf()
            label != null -> {
                lines?.let { stepLines[label] = it }
                lines = mutableListOf()
            }
            else -> lines?.add(line)
        }
    }
    check(stepLines.keys.toList() == iconProbeSteps.map { it.label }) { "L3-4 failed: the probe's markers were ${stepLines.keys}\n${r.output.takeLast(3000)}" }
    val created = Regex("""xdg_toplevel_icon_manager_v1$id\.create_icon\(""")
    val set = Regex("""xdg_toplevel_icon_manager_v1$id\.set_icon\(""")
    val destroyed = Regex("""xdg_toplevel_icon_v1$id\.destroy\(\)""")
    val added = Regex("""xdg_toplevel_icon_v1$id\.add_buffer\(wl_buffer($id), """)
    for (step in iconProbeSteps) {
        val seg = stepLines.getValue(step.label)
        val creates = seg.count(created::containsMatchIn)
        val sets = seg.count(set::containsMatchIn)
        val destroys = seg.count(destroyed::containsMatchIn)
        val buffer = seg.firstNotNullOfOrNull { added.find(it)?.groupValues?.get(1) }
        val size = buffer?.let { b ->
            val made = Regex("""create_buffer\(new id wl_buffer${Regex.escape(b)}, \d+, (\d+), (\d+), """)
            seg.firstNotNullOfOrNull { made.find(it) }?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
        }
        println("  ${step.label}: create_icon=$creates set_icon=$sets destroy=$destroys buffer=${size?.let { "${it.first}x${it.second}" }}")
        if (bound && step.replaces) {
            check(creates == 1 && sets == 1 && destroys == (if (step.destroysOld) 1 else 0)) {
                "L3-4 failed: '${step.label}' should replace the toplevel's icon once: create_icon=$creates set_icon=$sets destroy=$destroys"
            }
            check(size == step.bufferSide to step.bufferSide) { "L3-4 failed: '${step.label}' icon buffer $size, want ${step.bufferSide}x${step.bufferSide}" }
        } else {
            check(creates == 0 && sets == 0 && destroys == 0 && buffer == null) {
                "L3-4 failed: '${step.label}' should leave the icon alone (protocol bound: $bound): create_icon=$creates set_icon=$sets destroy=$destroys"
            }
        }
    }
    println(
        when {
            bound -> "  PASS: the client bound xdg_toplevel_icon_manager_v1; the three-argument call, Big and Both replaced the xdg_toplevel_icon_v1 (non-square padded to 48x48); Small sent nothing"
            !built -> "  PASS: the library is built without xdg-toplevel-icon-v1 (wayland-protocols < 1.37), and no size sent an icon request"
            else -> "  PASS: the compositor has no xdg_toplevel_icon_manager_v1, and no size sent an icon request"
        }
    )
}

/** Whether the native library's binary holds [text]: a Wayland interface's name is there only when it is built in. */
private fun nativeLibraryNames(text: String): Boolean {
    val lib = Path.of(checkNotNull(System.getProperty("compose.dcomp.native.path")) { "compose.dcomp.native.path is unset" })
    val bytes = Files.readAllBytes(lib)
    val needle = text.toByteArray(Charsets.US_ASCII)
    return (0..bytes.size - needle.size).any { i -> needle.indices.all { bytes[i + it] == needle[it] } }
}
