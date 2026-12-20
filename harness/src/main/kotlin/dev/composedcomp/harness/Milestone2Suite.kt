package dev.composedcomp.harness

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.NativeUnderlayPlane
import dev.composedcomp.SyntheticUnderlaySurface
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(UnsafeNativeHandleApi::class)
internal fun runMilestone2Suite() {
    runM2DragResize50PlusSteps()
    runM2FramePacingAndIdleBehavior()
    runM2DeviceResetRecovery()
    runM2OverlayAndClipPlanes()
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runM2DragResize50PlusSteps() {
    println("[M2-1] Running 60-step programmatic drag-resize with live DWM frame capture + underlay bounds sync...")
    val totalSteps = 60
    val blankFrames = AtomicInteger(0)
    val boundsSyncFailures = AtomicInteger(0)
    val capturedSteps = AtomicInteger(0)
    val underlayRectRef = AtomicReference<Rect?>(null)
    val winState = DirectCompositionWindowState(
        initialTitle = "compose-dcomp M2 60-Step Drag-Resize",
        initialDarkTitleBar = true,
    )

    val runRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 640,
            heightDp = 420,
            x = 60,
            y = 60,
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
            val synth = createSyntheticUnderlay(360, 320)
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
                Win32TestBridge.setForeground(hwnd)
                delay(180L)

                Win32TestBridge.sendMessage(hwnd, Win32TestBridge.WM_ENTERSIZEMOVE, 0L, 0L)

                for (step in 0 until totalSteps) {
                    val t = step.toFloat() / (totalSteps - 1).toFloat()
                    // Strict triangle wave with 60 distinct consecutive sizes (step 29 = 1.0, step 30 = 29/30)
                    val wave = if (step < 30) (step + 1) / 30f else (59 - step) / 30f
                    val targetW = (640 + (540 * wave)).roundToInt()
                    val targetH = (420 + (320 * wave)).roundToInt()

                    synthRef.get()?.renderFrame(0.5f + t * 3.0f)

                    Win32TestBridge.moveWindow(hwnd, 60, 60, targetW, targetH, true)
                    Win32TestBridge.dwmFlush()

                    val cap = Win32TestBridge.captureClient(hwnd)
                    if (cap == null || cap.isUniformWhiteOrBlank()) {
                        blankFrames.incrementAndGet()
                        println("  [WARN] Blank/null frame at step=$step target=${targetW}x${targetH} cap=${cap?.width}x${cap?.height}")
                    } else {
                        capturedSteps.incrementAndGet()
                        val uRect = underlayRectRef.get()
                        if (uRect != null) {
                            val greenHits = cap.countGreenBorderPixels(
                                uRect.left.roundToInt(),
                                uRect.top.roundToInt(),
                                uRect.right.roundToInt(),
                                uRect.bottom.roundToInt(),
                            )
                            val expectedMinBorder = ((uRect.width + uRect.height) * 0.5f).roundToInt().coerceAtLeast(100)
                            if (greenHits < expectedMinBorder) {
                                boundsSyncFailures.incrementAndGet()
                                println("  [WARN] Low underlay green border hits ($greenHits < $expectedMinBorder) at step=$step uRect=$uRect")
                            }
                        }
                        if (step == 0 || step == 29 || step == 59) {
                            PngWriter.writeBgraPng(
                                Win32TestBridge.capturesDir.resolve("m2_resize_step$step.png"),
                                cap.bgra, cap.width, cap.height,
                            )
                        }
                    }
                }

                Win32TestBridge.sendMessage(hwnd, Win32TestBridge.WM_EXITSIZEMOVE, 0L, 0L)
                delay(80L)
            } finally {
                windowState.close()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xF0111623), Color(0xF01B2438))))
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1.4f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .border(2.dp, Color(0xCC4FC3F7), RoundedCornerShape(10.dp))
                ) {
                    planeState?.let { p ->
                        NativeUnderlayPlane(
                            plane = p,
                            modifier = Modifier.fillMaxSize(),
                            punchTransparentHole = true,
                            onBoundsPxChanged = { r ->
                                underlayRectRef.set(r)
                                synthRef.get()?.resize(r.width.roundToInt().coerceAtLeast(1), r.height.roundToInt().coerceAtLeast(1))
                            },
                        )
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(12.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xAA0A101C))
                            .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        BasicText(
                            text = "Live Sync Resize: ${windowState.sizePx.width}x${windowState.sizePx.height} (step #${windowState.syncResizeCount})",
                            style = TextStyle(color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(12.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xB50C1422))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        BasicText(
                            text = "Atomic DComp::Commit",
                            style = TextStyle(color = Color(0xFF80DEEA), fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xE8161E30))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BasicText(
                        text = "Zero-Flash Resize Panel",
                        style = TextStyle(color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                    )
                    BasicText(
                        text = "Window: ${windowState.sizePx.width} x ${windowState.sizePx.height} px",
                        style = TextStyle(color = Color(0xFFCFD8DC), fontSize = 13.sp),
                    )
                    BasicText(
                        text = "DPI Scale: ${(windowState.dpiScale * 100).roundToInt()}%",
                        style = TextStyle(color = Color(0xFF80CBC4), fontSize = 13.sp),
                    )
                    BasicText(
                        text = "Sync Resizes: ${windowState.syncResizeCount}",
                        style = TextStyle(color = Color(0xFFFFCC80), fontSize = 13.sp),
                    )
                }
            }
        }
    }

    println(
        "  steps=$totalSteps captured=${capturedSteps.get()} syncResizes=${runRes.syncResizeCount} " +
            "blankFrames=${blankFrames.get()} boundsSyncFailures=${boundsSyncFailures.get()} " +
            "debugErrors=${runRes.debugErrorCount} liveObjects=${runRes.liveObjectCount}"
    )
    check(runRes.debugLayerActive && runRes.dxgiDebugAvailable) { "M2-1 failed: Debug Layer or DXGI Debug not active" }
    check(capturedSteps.get() == totalSteps) { "M2-1 failed: expected $totalSteps captured resize frames, got ${capturedSteps.get()}" }
    check(runRes.syncResizeCount >= totalSteps.toLong()) { "M2-1 failed: expected syncResizes >= $totalSteps, got ${runRes.syncResizeCount}" }
    check(blankFrames.get() == 0) { "M2-1 failed: detected ${blankFrames.get()} blank/white frames during resize!" }
    check(boundsSyncFailures.get() == 0) { "M2-1 failed: detected ${boundsSyncFailures.get()} underlay bounds desyncs during resize!" }
    check(runRes.debugErrorCount == 0) { "M2-1 failed: D3D12 Debug Layer reported ${runRes.debugErrorCount} errors!" }
    check(runRes.liveObjectCount == 0) { "M2-1 failed: reported ${runRes.liveObjectCount} leaked live objects!" }
    println("  PASS: 60 resize steps, 0 blank/white frames, 0 underlay desyncs, 0 D3D12 errors, 0 leaks!")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runM2FramePacingAndIdleBehavior() {
    val displayHz = Win32TestBridge.getDisplayRefreshRateHz()
    val expectedIntervalMs = 1000.0 / displayHz.toDouble()

    println("[M2-2A] Measuring animated VSync frame pacing (monitor=${displayHz}Hz, expected=${"%.2f".format(expectedIntervalMs)}ms/frame)...")
    val animState = DirectCompositionWindowState(initialTitle = "compose-dcomp M2 VSync Pacing")
    val animRes = runDirectCompositionWindow(
        state = animState,
        config = DirectCompositionConfig(
            title = animState.title,
            widthDp = 720,
            heightDp = 480,
            x = 100,
            y = 100,
            darkTitleBar = true,
            enableDebugLayer = true,
            vsync = true,
        ),
        recordFrameTimestamps = true,
        onCloseRequest = { animState.close() },
    ) {
        LaunchedEffect(Unit) {
            delay(1300L)
            windowState.close()
        }

        val transition = rememberInfiniteTransition(label = "pacing")
        val phase by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "phase",
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color(0xFF0E1B30),
                            Color(0.15f + 0.35f * phase, 0.35f, 0.70f, 1f),
                        )
                    )
                )
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "VSync Frame Pacing Phase=${(phase * 100).roundToInt()}%",
                style = TextStyle(color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold),
            )
        }
    }

    val ts = animRes.frameTimestampsNanos
    check(ts.size >= 25) { "M2-2A failed: too few animated frames recorded (${ts.size})" }
    val steadyTs = ts.drop(10.coerceAtMost(ts.size / 3))
    val deltasMs = (1 until steadyTs.size).map { (steadyTs[it] - steadyTs[it - 1]) / 1_000_000.0 }.sorted()
    val medianMs = deltasMs[deltasMs.size / 2]
    val p95Ms = deltasMs[((deltasMs.size - 1) * 0.95).roundToInt()]
    val totalSec = (steadyTs.last() - steadyTs.first()) / 1_000_000_000.0
    val measuredFps = if (totalSec > 0.0) (steadyTs.size - 1) / totalSec else 0.0

    println(
        "  monitor=${displayHz}Hz totalFrames=${ts.size} steadyFrames=${steadyTs.size} " +
            "measuredFps=${"%.1f".format(measuredFps)} medianMs=${"%.2f".format(medianMs)} " +
            "p95Ms=${"%.2f".format(p95Ms)} expectedMs=${"%.2f".format(expectedIntervalMs)} " +
            "debugErrors=${animRes.debugErrorCount} liveObjects=${animRes.liveObjectCount}"
    )
    val minExpectedFps = if (animRes.isWarpAdapter) 25.0 else displayHz * 0.70
    val maxExpectedFps = displayHz * 1.20
    check(measuredFps in minExpectedFps..maxExpectedFps) {
        "M2-2A failed: measuredFps=${"%.1f".format(measuredFps)} out of expected VSync range [${"%.1f".format(minExpectedFps)}, ${"%.1f".format(maxExpectedFps)}] for ${displayHz}Hz monitor"
    }
    if (!animRes.isWarpAdapter) {
        check(medianMs <= expectedIntervalMs * 1.45) {
            "M2-2A failed: median frame interval ${"%.2f".format(medianMs)}ms exceeded 1.45x expected ${"%.2f".format(expectedIntervalMs)}ms"
        }
    }
    check(animRes.debugErrorCount == 0) { "M2-2A failed: debugErrorCount=${animRes.debugErrorCount}" }
    check(animRes.liveObjectCount == 0) { "M2-2A failed: liveObjectCount=${animRes.liveObjectCount}" }
    println("  PASS: VSync animated pacing steady at ${"%.1f".format(measuredFps)} fps (median=${"%.2f".format(medianMs)}ms) on ${displayHz}Hz display!")

    println("[M2-2B] Measuring idle Compose redraws (target: 0 presents/sec) while synthetic underlay animates at 60fps...")
    val idleState = DirectCompositionWindowState(initialTitle = "compose-dcomp M2 Idle 0-Redraw Test")
    val composeDeltaRef = AtomicLong(-1L)
    val underlayDeltaRef = AtomicLong(-1L)
    val composeWakeDeltaRef = AtomicLong(-1L)
    val underlayChangedPixelsRef = AtomicInteger(0)
    val underlayRectRef = AtomicReference<Rect?>(null)

    val idleRes = runDirectCompositionWindow(
        state = idleState,
        config = DirectCompositionConfig(
            title = idleState.title,
            widthDp = 900,
            heightDp = 560,
            x = 90,
            y = 90,
            darkTitleBar = true,
            enableDebugLayer = true,
            vsync = true,
        ),
        onCloseRequest = { idleState.close() },
    ) {
        var wakeCounter by remember { mutableIntStateOf(0) }
        var planeState by remember { mutableStateOf<CompositionPlane?>(null) }
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }

        DisposableEffect(Unit) {
            val running = AtomicBoolean(true)
            val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val synth = createSyntheticUnderlay(600, 440)
            plane.attachDxgiSwapChain(synth.swapChainHandle)
            synth.renderFrame(0f)
            synthRef.set(synth)
            planeState = plane

            val thread = Thread({
                val t0 = System.nanoTime()
                while (running.get()) {
                    val sec = (System.nanoTime() - t0) / 1_000_000_000f
                    synthRef.get()?.renderFrame(sec)
                    try {
                        Thread.sleep(16L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "m2-idle-underlay-60fps").apply {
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
                Win32TestBridge.setForeground(hwnd)
                delay(450L)

                val c0 = windowState.composePresentCount
                val u0 = synthRef.get()?.presentCount ?: 0L
                val capA = Win32TestBridge.captureClient(hwnd)
                if (capA != null) {
                    PngWriter.writeBgraPng(Win32TestBridge.capturesDir.resolve("m2_idle_2plane.png"), capA.bgra, capA.width, capA.height)
                }

                delay(700L)
                val capB = Win32TestBridge.captureClient(hwnd)
                delay(1300L)

                val c1 = windowState.composePresentCount
                val u1 = synthRef.get()?.presentCount ?: 0L
                composeDeltaRef.set(c1 - c0)
                underlayDeltaRef.set(u1 - u0)

                val uRect = underlayRectRef.get()
                if (capA != null && capB != null && uRect != null && capA.width == capB.width && capA.height == capB.height) {
                    var diffCount = 0
                    val l = (uRect.left.roundToInt() + 10).coerceIn(0, capA.width - 1)
                    val r = (uRect.right.roundToInt() - 10).coerceIn(l + 1, capA.width)
                    val t = (uRect.top.roundToInt() + 80).coerceIn(0, capA.height - 1)
                    val b = (uRect.bottom.roundToInt() - 10).coerceIn(t + 1, capA.height)
                    var y = t
                    while (y < b) {
                        var x = l
                        while (x < r) {
                            val (r1, g1, b1) = capA.pixelRgb(x, y)
                            val (r2, g2, b2) = capB.pixelRgb(x, y)
                            if (abs(r1 - r2) + abs(g1 - g2) + abs(b1 - b2) > 24) {
                                diffCount++
                            }
                            x += 2
                        }
                        y += 2
                    }
                    underlayChangedPixelsRef.set(diffCount)
                }

                wakeCounter++
                delay(120L)
                val c2 = windowState.composePresentCount
                composeWakeDeltaRef.set(c2 - c1)
            } finally {
                windowState.close()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF0121826))
                .padding(16.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(12.dp))
                    .border(2.dp, Color(0xAA4FC3F7), RoundedCornerShape(12.dp))
            ) {
                planeState?.let { p ->
                    NativeUnderlayPlane(
                        plane = p,
                        modifier = Modifier.fillMaxSize(),
                        punchTransparentHole = true,
                        onBoundsPxChanged = { r ->
                            underlayRectRef.set(r)
                            synthRef.get()?.resize(r.width.roundToInt().coerceAtLeast(1), r.height.roundToInt().coerceAtLeast(1))
                        },
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(16.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xB00B111E))
                        .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    BasicText(
                        text = "Static Compose OSD (wake=$wakeCounter) over Live 60fps Hardware Underlay",
                        style = TextStyle(color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }
    }

    val cDelta = composeDeltaRef.get()
    val uDelta = underlayDeltaRef.get()
    val wakeDelta = composeWakeDeltaRef.get()
    val movedPx = underlayChangedPixelsRef.get()
    println(
        "  2.0s idle window: composeDelta=$cDelta (0.0 presents/sec), underlayDelta=$uDelta (~${uDelta / 2} fps), " +
            "underlayMovedPixels=$movedPx, composeWakeDelta=$wakeDelta, " +
            "debugErrors=${idleRes.debugErrorCount}, liveObjects=${idleRes.liveObjectCount}"
    )
    check(cDelta == 0L) { "M2-2B failed: expected 0 Compose presents during 2.0s static window, got $cDelta!" }
    check(uDelta >= 85L) { "M2-2B failed: expected >= 85 underlay presents during 2.0s (~60fps), got $uDelta" }
    check(movedPx >= 500) { "M2-2B failed: underlay did not visibly animate on screen during idle window (movedPx=$movedPx)" }
    check(wakeDelta >= 1L) { "M2-2B failed: Compose did not wake immediately on invalidation (wakeDelta=$wakeDelta)" }
    check(idleRes.debugErrorCount == 0) { "M2-2B failed: debugErrorCount=${idleRes.debugErrorCount}" }
    check(idleRes.liveObjectCount == 0) { "M2-2B failed: liveObjectCount=${idleRes.liveObjectCount}" }
    println("  PASS: 0 Compose presents/sec while underlay animated at ~${uDelta / 2}fps + immediate wakeup verified!")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runM2DeviceResetRecovery() {
    println("[M2-3] Testing DXGI_ERROR_DEVICE_REMOVED / full graphics recreation recovery (HW -> WARP -> HW)...")
    val winState = DirectCompositionWindowState(initialTitle = "compose-dcomp M2 Device Recovery Test")
    val sawInitialHw = AtomicBoolean(false)
    val sawWarpRecovery = AtomicBoolean(false)
    val sawSecondRecovery = AtomicBoolean(false)
    val warpCapOk = AtomicBoolean(false)
    val hwCapOk = AtomicBoolean(false)
    val hwGreenHits = AtomicInteger(0)
    val underlayRectRef = AtomicReference<Rect?>(null)

    val runRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 820,
            heightDp = 500,
            x = 120,
            y = 120,
            darkTitleBar = true,
            enableDebugLayer = true,
            preferWarp = false,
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
            synth.renderFrame(0.2f)
            synthRef.set(synth)
            planeState = plane

            val lifecycle = addGraphicsLifecycleListener(
                onBeforeRelease = {
                    plane.attachDxgiSwapChain(0L)
                    synthRef.getAndSet(null)?.close()
                },
                onAfterRecreate = {
                    val uRect = underlayRectRef.get()
                    val w = uRect?.width?.roundToInt()?.coerceAtLeast(1) ?: 480
                    val h = uRect?.height?.roundToInt()?.coerceAtLeast(1) ?: 360
                    val fresh = createSyntheticUnderlay(w, h)
                    synthRef.set(fresh)
                    plane.attachDxgiSwapChain(fresh.swapChainHandle)
                    fresh.renderFrame(0.9f)
                },
            )
            onDispose {
                lifecycle.close()
                planeState = null
                synthRef.getAndSet(null)?.close()
                plane.close()
            }
        }

        LaunchedEffect(Unit) {
            try {
                Win32TestBridge.setForeground(hwnd)
                delay(150L)
                sawInitialHw.set(!windowState.isWarpAdapter)

                recreateGraphics(preferWarp = true)
                delay(180L)
                Win32TestBridge.dwmFlush()
                sawWarpRecovery.set(windowState.isWarpAdapter)
                val warpCap = Win32TestBridge.captureClient(hwnd)
                warpCapOk.set(warpCap != null && !warpCap.isUniformWhiteOrBlank())

                recreateGraphics(preferWarp = false)
                delay(180L)
                Win32TestBridge.dwmFlush()
                sawSecondRecovery.set(!sawInitialHw.get() || !windowState.isWarpAdapter)
                val hwCap = Win32TestBridge.captureClient(hwnd)
                hwCapOk.set(hwCap != null && !hwCap.isUniformWhiteOrBlank())
                val uRect = underlayRectRef.get()
                if (hwCap != null && uRect != null) {
                    hwGreenHits.set(
                        hwCap.countGreenBorderPixels(
                            uRect.left.roundToInt(),
                            uRect.top.roundToInt(),
                            uRect.right.roundToInt(),
                            uRect.bottom.roundToInt(),
                        )
                    )
                }
            } finally {
                windowState.close()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF0151C2B))
                .padding(16.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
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
                            synthRef.get()?.resize(r.width.roundToInt().coerceAtLeast(1), r.height.roundToInt().coerceAtLeast(1))
                        },
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(14.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xB80B101C))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    BasicText(
                        text = "Active Adapter: ${windowState.adapterName} (WARP=${windowState.isWarpAdapter})",
                        style = TextStyle(color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }
    }

    println(
        "  initialHW=${sawInitialHw.get()} warpRecovery=${sawWarpRecovery.get()} warpCapOk=${warpCapOk.get()} " +
            "secondRecovery=${sawSecondRecovery.get()} hwCapOk=${hwCapOk.get()} hwGreenHits=${hwGreenHits.get()} " +
            "debugErrors=${runRes.debugErrorCount} liveObjects=${runRes.liveObjectCount}"
    )
    check(sawWarpRecovery.get() && warpCapOk.get()) { "M2-3 failed: WARP recovery or capture failed" }
    check(sawSecondRecovery.get() && hwCapOk.get()) { "M2-3 failed: post-recovery capture failed" }
    check(hwGreenHits.get() >= 50) { "M2-3 failed: underlay green border not restored after recovery (${hwGreenHits.get()})" }
    check(runRes.debugErrorCount == 0) { "M2-3 failed: debugErrorCount=${runRes.debugErrorCount}" }
    check(runRes.liveObjectCount == 0) { "M2-3 failed: liveObjectCount=${runRes.liveObjectCount}" }
    println("  PASS: full device recreation succeeded with 0 D3D12 errors & 0 live leaks!")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runM2OverlayAndClipPlanes() {
    println("[M2-4] Verifying Overlay plane layer, multi-plane zOrder visibility toggle, nativeVisualHandle, and clip bounds...")
    val winState = DirectCompositionWindowState(initialTitle = "compose-dcomp M2 Overlay & Clip Planes")
    val overlayVisibleOk = AtomicBoolean(false)
    val overlayHiddenOk = AtomicBoolean(false)
    val clippedOutOk = AtomicBoolean(false)
    val visualHandlesValid = AtomicBoolean(false)

    val runRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 760,
            heightDp = 460,
            x = 120,
            y = 120,
            enableDebugLayer = true,
            vsync = true,
        ),
        onCloseRequest = { winState.close() },
    ) {
        val overlayPlaneRef = remember { AtomicReference<CompositionPlane?>(null) }
        val underlay2Ref = remember { AtomicReference<CompositionPlane?>(null) }
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }

        DisposableEffect(Unit) {
            val u1 = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val u2 = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val overlay = createPlane(CompositionPlaneLayer.Overlay, zOrder = 5)
            val synth = createSyntheticUnderlay(300, 200)
            overlay.attachDxgiSwapChain(synth.swapChainHandle)
            // Position overlay over the center of opaque Compose UI, clipped on the right half
            overlay.setBounds(
                boundsPx = Rect(100f, 100f, 400f, 300f),
                clipPx = Rect(100f, 100f, 250f, 300f),
            )
            synth.renderFrame(0.4f)
            visualHandlesValid.set(
                u1.nativeVisualHandle != 0L && u2.nativeVisualHandle != 0L && overlay.nativeVisualHandle != 0L
            )
            // Exercise zOrder visibility toggle stability on equal-zOrder underlays
            u1.isVisible = false
            u1.isVisible = true

            overlayPlaneRef.set(overlay)
            underlay2Ref.set(u2)
            synthRef.set(synth)
            onDispose {
                synthRef.getAndSet(null)?.close()
                overlayPlaneRef.getAndSet(null)?.close()
                underlay2Ref.getAndSet(null)?.close()
                u1.close()
            }
        }

        LaunchedEffect(Unit) {
            try {
                Win32TestBridge.setForeground(hwnd)
                delay(200L)
                Win32TestBridge.dwmFlush()
                val capVis = Win32TestBridge.captureClient(hwnd)
                if (capVis != null) {
                    // Overlay top-left edge (100..250) should show green border; clipped right edge (396..400) must NOT!
                    val visibleGreen = capVis.countGreenBorderPixels(100, 100, 250, 110)
                    val clippedRightGreen = capVis.countGreenBorderPixels(392, 100, 400, 300)
                    overlayVisibleOk.set(visibleGreen >= 100)
                    clippedOutOk.set(clippedRightGreen == 0)
                }

                // Hide overlay plane and verify opaque Compose background replaces it cleanly
                overlayPlaneRef.get()?.isVisible = false
                delay(150L)
                Win32TestBridge.dwmFlush()
                val capHidden = Win32TestBridge.captureClient(hwnd)
                if (capHidden != null) {
                    val hiddenGreen = capHidden.countGreenBorderPixels(100, 100, 250, 110)
                    overlayHiddenOk.set(hiddenGreen == 0)
                }
            } finally {
                windowState.close()
            }
        }

        // Solid dark opaque Compose background (overlay plane composites ABOVE it)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF1A1E2B))
                .padding(20.dp)
        ) {
            BasicText(
                text = "Overlay Plane + Clip Rect + Z-Order Visibility Test",
                style = TextStyle(color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold),
            )
        }
    }

    println(
        "  handlesValid=${visualHandlesValid.get()} overlayVisible=${overlayVisibleOk.get()} " +
            "clippedOut=${clippedOutOk.get()} overlayHidden=${overlayHiddenOk.get()} " +
            "debugErrors=${runRes.debugErrorCount} liveObjects=${runRes.liveObjectCount}"
    )
    check(visualHandlesValid.get()) { "M2-4 failed: nativeVisualHandle was 0" }
    check(overlayVisibleOk.get()) { "M2-4 failed: overlay plane not visible above opaque Compose" }
    check(clippedOutOk.get()) { "M2-4 failed: overlay plane right half was not clipped by clipPx!" }
    check(overlayHiddenOk.get()) { "M2-4 failed: overlay plane remained visible after isVisible=false" }
    check(runRes.debugErrorCount == 0) { "M2-4 failed: debugErrorCount=${runRes.debugErrorCount}" }
    check(runRes.liveObjectCount == 0) { "M2-4 failed: liveObjectCount=${runRes.liveObjectCount}" }
    println("  PASS: Overlay plane, clip rect, visibility toggle & zOrder verified with 0 errors/leaks!")
}
