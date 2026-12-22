package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import dev.composedcomp.testkit.SyntheticSurface
import kotlinx.coroutines.delay

private const val INSET = 60

internal val pacingSuite = listOf(
    HarnessTest("animation is paced to the display", body = ::animationPacing),
    HarnessTest("static UI draws nothing while an underlay animates", body = ::idleIsFree),
)

private fun animationPacing() {
    val frameTimes = ArrayList<Long>()
    val clock = mutableLongStateOf(0L)
    val result = harnessWindow(
        onFramePresented = { frameTimes += it.lastFrameNanos },
        content = {
            LaunchedEffect(Unit) { while (true) withFrameNanos { clock.longValue = it } }
            Box(Modifier.fillMaxSize().background(PanelColor).drawBehind {
                val x = (clock.longValue / 1_000_000L % 1_000L) / 1_000f * size.width
                drawRect(Color.White, Offset(x, 0f), Size(20f, size.height))
            })
        },
    ) {
        awaitShown()
        eventually("120 animated frames", 20_000L) { frameTimes.size >= 120 }
    }

    val steady = frameTimes.drop(20)
    val fps = (steady.size - 1) * 1e9 / (steady.last() - steady.first())
    val hz = refreshRateHz()
    println("  %.1f fps on a %s Hz display (software=%s)".format(fps, hz ?: "unknown", result.isWarpAdapter))
    // Software rasterizers may miss vsync; nothing may run faster than it.
    check(fps >= if (result.isWarpAdapter || hz == null) 15.0 else hz * 0.7) { "Too slow: %.1f fps".format(fps) }
    if (hz == null) skip("no upper bound: the display refresh rate is unknown")
    check(fps <= hz * 1.2) { "Not paced: %.1f fps on a %.0f Hz display".format(fps, hz) }
}

private fun refreshRateHz(): Double? {
    if (isWindows) return Win32.displayHz().toDouble()
    if (!Compositor.isSway) return null
    val mode = Regex("\"current_mode\"\\s*:\\s*\\{[^}]*\"refresh\"\\s*:\\s*(\\d+)")
        .find(Compositor.swaymsg("-t", "get_outputs", "-r")) ?: return null
    return (mode.groupValues[1].toLong() / 1000.0).takeIf { it > 0.0 }
}

private fun idleIsFree() {
    val wake = mutableStateOf(false)
    var surface: SyntheticSurface? = null
    harnessWindow(content = {
        val synthetic = rememberSyntheticSurface(animate = true)
        SideEffect { surface = synthetic?.surface }
        Box(Modifier.fillMaxSize().background(if (wake.value) Color.DarkGray else PanelColor)) {
            if (synthetic != null) {
                SyntheticUnderlay(synthetic, Modifier.insetPx(INSET))
            }
        }
    }) {
        awaitShown()
        awaitPixels("underlay") { it.borderProblem(INSET, INSET, it.width - INSET, it.height - INSET) }

        // Showing and focusing the window requests frames of their own; let those finish first.
        var lastCount = -1L
        var lastChange = System.nanoTime()
        eventually("startup frames to finish") {
            val count = windowState.telemetry.composePresentCount
            if (count != lastCount) {
                lastCount = count
                lastChange = System.nanoTime()
            }
            System.nanoTime() - lastChange > 250_000_000L
        }

        val producer = checkNotNull(surface)
        // The underlay keeps moving on screen while Compose stays asleep for the whole window.
        val framesBefore = windowState.telemetry.composePresentCount
        val producedBefore = producer.presentCount
        val first = captureWindow()
        delay(2_000L)
        val second = captureWindow()
        val frames = windowState.telemetry.composePresentCount - framesBefore
        val produced = producer.presentCount - producedBefore
        check(frames == 0L) { "Compose drew $frames frames while static" }
        check(produced >= 40L) { "The producer only rendered $produced frames in 2 s" }
        val moved = first.changedPixels(second, INSET, INSET, first.width - INSET, first.height - INSET)
        check(moved >= 500) { "The underlay did not move on screen ($moved changed pixels)" }

        awaitNewFrame("a frame after a state change") { wake.value = true }
    }
}
