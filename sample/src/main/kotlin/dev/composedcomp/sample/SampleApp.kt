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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.runDirectCompositionWindow
import dev.composedcomp.testkit.SyntheticSurface
import kotlin.math.roundToInt

fun main() {
    runDirectCompositionWindow(
        state = DirectCompositionWindowState(initialTitle = "compose-dcomp sample"),
        config = DirectCompositionConfig(widthDp = 1100, heightDp = 720),
    ) {
        SampleContent()
    }
}

/** The sample UI. The verification harness renders it too. */
@Composable
fun DirectCompositionWindowScope.SampleContent() {
    var animateUi by remember { mutableStateOf(true) }
    var clicks by remember { mutableIntStateOf(0) }
    var lastKeyLabel by remember { mutableStateOf("None") }
    val textFieldState = rememberTextFieldState("Type here")
    val underlay = rememberVideoUnderlay()

    // Static UI costs nothing: with the animation paused the underlay keeps playing and Compose draws no frames.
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
            ) {
                if (underlay != null) {
                    NativeUnderlayPlane(
                        plane = underlay.plane,
                        modifier = Modifier.fillMaxSize(),
                        // Render at the slot's pixel size, so the content is never scaled.
                        onBoundsPxChanged = { rect ->
                            underlay.surface.resize(
                                rect.width.roundToInt().coerceAtLeast(1),
                                rect.height.roundToInt().coerceAtLeast(1),
                            )
                        },
                    )
                }

                // Translucent OSD composited over the live underlay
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
                            text = "Compose over a separate hardware plane",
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
                        text = if (animateUi) "Compose: Animated (pulse=${(pulse * 100).roundToInt()}%)" else "Compose: static (no redraws)",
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
                    text = "Compose controls",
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
                    text = "Last key: $lastKeyLabel",
                    style = TextStyle(color = Color(0xFFB0BEC5), fontSize = 12.sp),
                )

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
                    text = "Scrollable list",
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
                        ) {
                            BasicText(
                                text = "Row #$index",
                                style = TextStyle(color = Color(0xFFECEFF1), fontSize = 13.sp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private class VideoUnderlay(val plane: CompositionPlane, val surface: SyntheticSurface)

/**
 * Creates a plane with a producer thread behind it, as a video player would. Native resources belong in a
 * [DisposableEffect], never in `remember`: a composition that is abandoned would leak them.
 */
@Composable
private fun DirectCompositionWindowScope.rememberVideoUnderlay(): VideoUnderlay? {
    var underlay by remember { mutableStateOf<VideoUnderlay?>(null) }

    DisposableEffect(Unit) {
        val plane = createPlane(CompositionPlaneLayer.Underlay)
        // Real renderers must do what SyntheticSurface does internally: release every GPU object in
        // addGraphicsLifecycleListener(onBeforeRelease) and rebuild it in onAfterRecreate.
        val surface = SyntheticSurface.create(this@rememberVideoUnderlay, plane, 640, 360)
        surface.renderFrame(0f)
        underlay = VideoUnderlay(plane, surface)

        val producer = Thread({
            val start = System.nanoTime()
            try {
                while (true) {
                    surface.renderFrame((System.nanoTime() - start) / 1e9f)
                    Thread.sleep(16L)
                }
            } catch (_: InterruptedException) {
                // Disposed.
            }
        }, "sample-video").apply {
            isDaemon = true
            start()
        }

        onDispose {
            producer.interrupt()
            producer.join()
            underlay = null
            // Content first, then the plane that shows it.
            surface.close()
            plane.close()
        }
    }
    return underlay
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
