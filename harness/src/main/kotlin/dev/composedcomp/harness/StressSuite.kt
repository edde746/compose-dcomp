package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.concurrent.thread

internal val stressSuite = listOf(
    HarnessTest("eight threads write state while the UI recomposes", body = ::concurrentStateWrites),
    HarnessTest("windows open and close with a live producer thread", body = ::windowChurn),
)

private fun concurrentStateWrites() {
    val uiThread = Thread.currentThread()
    val offsetX = mutableIntStateOf(0)
    val widthDp = mutableIntStateOf(160)
    val items = mutableIntStateOf(10)
    var rectCallbacks = 0
    var wrongThread: Thread? = null
    fun requireUiThread() {
        if (Thread.currentThread() !== uiThread) wrongThread = Thread.currentThread()
    }

    harnessWindow(content = {
        requireUiThread()
        Column(Modifier.fillMaxSize().background(PanelColor)) {
            Box(
                Modifier.offset { IntOffset(offsetX.intValue, 0) }.width(widthDp.intValue.dp).height(40.dp)
                    .background(Color.White)
                    // Throttled, not debounced: a box that moves every frame never goes quiet.
                    .onLayoutRectChanged(throttleMillis = 8L) {
                        requireUiThread()
                        rectCallbacks++
                    },
            )
            repeat(items.intValue) { i ->
                BasicText(
                    "row $i of ${items.intValue}",
                    Modifier.fillMaxWidth().height(20.dp).onLayoutRectChanged(debounceMillis = 12L) { requireUiThread() },
                )
            }
        }
    }) {
        awaitShown()
        val workers = List(8) { worker ->
            thread(isDaemon = true, name = "stress-$worker") {
                var i = worker
                while (!Thread.currentThread().isInterrupted) {
                    i++
                    when (worker % 3) {
                        0 -> offsetX.intValue = i * 7 % 240
                        1 -> widthDp.intValue = 120 + i * 11 % 220
                        else -> items.intValue = 6 + i % 18
                    }
                    if (i % 4 == 0) Thread.yield()
                }
            }
        }
        try {
            val target = windowState.telemetry.composePresentCount + 60L
            eventually("60 frames and 20 layout callbacks under load", 30_000L) {
                windowState.telemetry.composePresentCount >= target && rectCallbacks >= 20
            }
        } finally {
            workers.forEach { it.stopAndJoin() }
        }
        check(wrongThread == null) { "Compose ran on $wrongThread" }
    }
}

private fun windowChurn() {
    repeat(8) { cycle ->
        harnessWindow(content = {
            val synthetic = rememberSyntheticSurface(animate = true)
            Box(Modifier.fillMaxSize().background(PanelColor)) {
                if (synthetic != null) SyntheticUnderlay(synthetic, Modifier.insetPx(20))
            }
        }) {
            awaitShown()
            // Close at different points of the producer's frame loop.
            delay(cycle * 7L)
        }
    }
}
