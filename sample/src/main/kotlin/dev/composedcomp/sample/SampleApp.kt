package dev.composedcomp.sample

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.NativeUnderlayPlane
import dev.composedcomp.SyntheticUnderlaySurface
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

private data class SampleOptions(
    val debugLayer: Boolean = false,
    val preferWarp: Boolean = false,
    val withUnderlay: Boolean = true,
    val staticUi: Boolean = false,
    val autoExitFrames: Int = 0,
    val autoExitMs: Long = 0L,
    val widthDp: Int = 1100,
    val heightDp: Int = 720,
)

private fun parseOptions(args: Array<String>): SampleOptions {
    var debugLayer = false
    var preferWarp = false
    var withUnderlay = true
    var staticUi = false
    var autoExitFrames = 0
    var autoExitMs = 0L
    var widthDp = 1100
    var heightDp = 720

    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--debug-layer" -> debugLayer = true
            "--prefer-warp" -> preferWarp = true
            "--no-underlay" -> withUnderlay = false
            "--with-underlay" -> withUnderlay = true
            "--static-ui" -> staticUi = true
            "--auto-exit-frames" -> autoExitFrames = args.getOrNull(++i)?.toIntOrNull() ?: 0
            "--auto-exit-ms" -> autoExitMs = args.getOrNull(++i)?.toLongOrNull() ?: 0L
            "--width" -> widthDp = args.getOrNull(++i)?.toIntOrNull() ?: 1100
            "--height" -> heightDp = args.getOrNull(++i)?.toIntOrNull() ?: 720
        }
        i++
    }
    return SampleOptions(
        debugLayer = debugLayer,
        preferWarp = preferWarp,
        withUnderlay = withUnderlay,
        staticUi = staticUi,
        autoExitFrames = autoExitFrames,
        autoExitMs = autoExitMs,
        widthDp = widthDp,
        heightDp = heightDp,
    )
}

@OptIn(UnsafeNativeHandleApi::class)
fun main(args: Array<String>) {
    val opts = parseOptions(args)
    val isLinux = System.getProperty("os.name", "").lowercase(java.util.Locale.ROOT).contains("linux")
    val state = DirectCompositionWindowState(
        initialTitle = if (isLinux) {
            "compose-dcomp • Zero-AWT Wayland + EGL Sample"
        } else {
            "compose-dcomp • Zero-AWT Win32 + DirectComposition Sample"
        },
        initialDarkTitleBar = true,
    )
    val underlayPresents = AtomicLong(0L)

    val result = runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(
            title = state.title,
            widthDp = opts.widthDp,
            heightDp = opts.heightDp,
            darkTitleBar = true,
            enableDebugLayer = opts.debugLayer,
            preferWarp = opts.preferWarp,
            vsync = true,
        ),
        recordFrameTimestamps = true,
        onFramePresented = { telemetry ->
            if (opts.autoExitFrames > 0 && telemetry.composePresentCount >= opts.autoExitFrames.toLong()) {
                state.close()
            }
        },
        onCloseRequest = { state.close() },
    ) {
        SampleRoot(opts, underlayPresents)
    }

    println(
        "RESULT_SUMMARY " +
            "composePresents=${result.composePresentCount} " +
            "underlayPresents=${underlayPresents.get()} " +
            "syncResizes=${result.syncResizeCount} " +
            "debugErrors=${result.debugErrorCount} " +
            "liveObjects=${result.liveObjectCount} " +
            "debugLayerActive=${result.debugLayerActive} " +
            "dxgiDebug=${result.dxgiDebugAvailable} " +
            "isWarp=${result.isWarpAdapter} " +
            "adapter=\"${result.adapterName}\""
    )
}

@OptIn(UnsafeNativeHandleApi::class)
@Composable
private fun DirectCompositionWindowScope.SampleRoot(
    opts: SampleOptions,
    underlayPresentsCounter: AtomicLong,
) {
    var animateUi by remember { mutableStateOf(!opts.staticUi) }
    var clicks by remember { mutableIntStateOf(0) }
    var lastKeyLabel by remember { mutableStateOf("None") }
    var rectCallbacks by remember { mutableIntStateOf(0) }
    val textFieldState = rememberTextFieldState("Type here — zero AWT!")

    if (opts.autoExitMs > 0L) {
        LaunchedEffect(Unit) {
            delay(opts.autoExitMs)
            windowState.close()
        }
    }

    // Native GPU resources allocated & disposed strictly inside DisposableEffect (zero leak on aborted composition;
    // AtomicReference ensures thread-safe reads from the 60fps background underlay producer thread).
    var underlayPlane by remember { mutableStateOf<CompositionPlane?>(null) }
    val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }
    val lastUnderlayBounds = remember { AtomicReference<Rect?>(null) }

    DisposableEffect(opts.withUnderlay) {
        val running = AtomicBoolean(true)
        var producerThread: Thread? = null
        var recreatedHandle: AutoCloseable? = null
        var plane: CompositionPlane? = null

        if (opts.withUnderlay) {
            val createdPlane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            plane = createdPlane
            underlayPlane = createdPlane

            val initialBounds = lastUnderlayBounds.get()
            val initW = initialBounds?.width?.roundToInt()?.coerceAtLeast(1) ?: 640
            val initH = initialBounds?.height?.roundToInt()?.coerceAtLeast(1) ?: 360
            val synth = createSyntheticUnderlay(initW, initH)
            synthRef.set(synth)
            createdPlane.attachDxgiSwapChain(synth.swapChainHandle)
            synth.renderFrame(0f)
            underlayPresentsCounter.set(synth.presentCount)

            recreatedHandle = addGraphicsLifecycleListener(
                onBeforeRelease = {
                    createdPlane.attachDxgiSwapChain(0L)
                    synthRef.getAndSet(null)?.close()
                },
                onAfterRecreate = {
                    val b = lastUnderlayBounds.get()
                    val rw = b?.width?.roundToInt()?.coerceAtLeast(1) ?: 640
                    val rh = b?.height?.roundToInt()?.coerceAtLeast(1) ?: 360
                    val fresh = createSyntheticUnderlay(rw, rh)
                    synthRef.set(fresh)
                    createdPlane.attachDxgiSwapChain(fresh.swapChainHandle)
                    fresh.renderFrame(0f)
                },
            )

            producerThread = Thread({
                val startNs = System.nanoTime()
                while (running.get()) {
                    val current = synthRef.get()
                    if (current != null) {
                        val t = (System.nanoTime() - startNs) / 1_000_000_000f
                        if (current.renderFrame(t)) {
                            underlayPresentsCounter.set(current.presentCount)
                        }
                    }
                    try {
                        Thread.sleep(16L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "synth-underlay-60fps").apply {
                isDaemon = true
                start()
            }
        }

        onDispose {
            running.set(false)
            producerThread?.interrupt()
            producerThread?.join(1000L)
            recreatedHandle?.close()
            synthRef.getAndSet(null)?.close()
            underlayPlane = null
            plane?.close()
        }
    }

    // Animated pulse (disabled when staticUi=true so idle frame rate drops to 0 Compose presents/sec!)
    val pulse = if (animateUi) {
        val transition = rememberInfiniteTransition(label = "pulse")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2400, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "pulseVal",
        ).value
    } else {
        0.5f
    }

    val panelBg = Brush.verticalGradient(
        colors = listOf(
            Color(0xF0111521),
            Color(0xF0182032),
        )
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown) {
                    lastKeyLabel = "code=${ev.key.keyCode}"
                    if (ev.key == Key.Escape) {
                        windowState.close()
                        return@onPreviewKeyEvent true
                    }
                }
                false
            }
            .background(panelBg)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Left: Hardware Underlay Video Viewport + Translucent Alpha-Blended Compose OSD
            Box(
                modifier = Modifier
                    .weight(1.4f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.5.dp, Color(0x804FC3F7), RoundedCornerShape(12.dp))
                    .onLayoutRectChanged(debounceMillis = 16L) {
                        rectCallbacks++
                    }
            ) {
                val activePlane = underlayPlane
                if (activePlane != null) {
                    NativeUnderlayPlane(
                        plane = activePlane,
                        modifier = Modifier.fillMaxSize(),
                        punchTransparentHole = true,
                        onBoundsPxChanged = { rect ->
                            lastUnderlayBounds.set(rect)
                            val w = rect.width.roundToInt().coerceAtLeast(1)
                            val h = rect.height.roundToInt().coerceAtLeast(1)
                            synthRef.get()?.resize(w, h)
                        },
                    )
                }

                // Translucent OSD header composited in hardware over the live 60fps underlay
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(14.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xA60B101C))
                        .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        BasicText(
                            text = "DirectComposition 2-Plane Hardware Compositing",
                            style = TextStyle(color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        )
                        BasicText(
                            text = "Adapter: ${windowState.adapterName} (${if (windowState.isWarpAdapter) "WARP" else "HW"}) • ${windowState.sizePx.width}x${windowState.sizePx.height} @ ${(windowState.dpiScale * 100).roundToInt()}%",
                            style = TextStyle(color = Color(0xCCCFD8DC), fontSize = 12.sp),
                        )
                    }
                }

                // Translucent OSD bottom transport bar
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(14.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xB80E1524))
                        .border(1.dp, Color(0x4480DEEA), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = if (animateUi) "Compose: Animated (pulse=${(pulse * 100).roundToInt()}%)" else "Compose: STATIC (0 redraws while underlay runs 60fps)",
                        style = TextStyle(color = Color(0xFFE0F7FA), fontSize = 12.sp),
                    )
                    OsdButton(
                        label = if (animateUi) "Pause UI Anim" else "Resume UI Anim",
                        accent = Color(0xFF26C6DA),
                        onClick = { animateUi = !animateUi },
                    )
                }
            }

            // Right: Interactive Compose Controls, Text Field, & Scrollable List
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xE6161C2C))
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BasicText(
                    text = "Zero-AWT Compose Controls",
                    style = TextStyle(color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                )

                val glowAlpha = 0.25f + 0.45f * pulse
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OsdButton(
                        label = "Clicks: $clicks",
                        accent = Color(0xFF7C4DFF).copy(alpha = 0.6f + 0.4f * pulse),
                        onClick = { clicks++ },
                    )
                    OsdButton(
                        label = if (windowState.placementMode == WindowPlacementMode.Fullscreen) "Exit FS" else "Fullscreen",
                        accent = Color(0xFF00BFA5),
                        onClick = {
                            windowState.placementMode = if (windowState.placementMode == WindowPlacementMode.Fullscreen) {
                                WindowPlacementMode.Normal
                            } else {
                                WindowPlacementMode.Fullscreen
                            }
                        },
                    )
                }

                BasicText(
                    text = "Last Key: $lastKeyLabel • RectCallbacks: $rectCallbacks • Resizes: ${windowState.syncResizeCount}",
                    style = TextStyle(color = Color(0xFFB0BEC5), fontSize = 12.sp),
                )

                // BasicTextField verifying cursor (IBEAM), typing (WM_CHAR), and Win32 clipboard
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF0C101B))
                        .border(1.dp, Color(0xFF4FC3F7).copy(alpha = glowAlpha), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    BasicTextField(
                        state = textFieldState,
                        textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
                        cursorBrush = SolidColor(Color(0xFF4FC3F7)),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                BasicText(
                    text = "Scrollable List (Mouse Wheel + Zero-AWT ScrollConfig)",
                    style = TextStyle(color = Color(0xFF90A4AE), fontSize = 12.sp, fontWeight = FontWeight.Medium),
                )

                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0x990B0F1A))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(60) { index ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (index % 2 == 0) Color(0x33263238) else Color(0x2237474F))
                                .pointerHoverIcon(PointerIcon.Hand)
                                .clickable { clicks++ }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            BasicText(
                                text = "DirectComposition Row #$index",
                                style = TextStyle(color = Color(0xFFECEFF1), fontSize = 13.sp),
                            )
                            BasicText(
                                text = "BGRA8 Premul",
                                style = TextStyle(color = Color(0xFF80CBC4), fontSize = 11.sp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OsdButton(
    label: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(accent.copy(alpha = 0.25f))
            .border(1.dp, accent, RoundedCornerShape(8.dp))
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        BasicText(
            text = label,
            style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
        )
    }
}
