package consumer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Opens a real window from the published artifacts on a runtime without `java.desktop`, draws text, and closes it.
 */
fun main() {
    check(ModuleLayer.boot().findModule("java.desktop").isEmpty) { "Run with --limit-modules excluding java.desktop" }

    val failures = mutableListOf<Throwable>()
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp consumer check")
    val result = runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(widthDp = 320, heightDp = 200),
        exceptionHandler = DirectCompositionExceptionHandler { failures += it },
    ) {
        Box(Modifier.fillMaxSize().background(Color.DarkGray)) {
            BasicText("consumer check")
        }
        LaunchedEffect(Unit) {
            while (state.telemetry.composePresentCount == 0L) delay(16)
            withContext(Dispatchers.Main) { state.close() }
        }
    }

    failures.firstOrNull()?.let { throw it }
    check(result.telemetry.composePresentCount > 0) { "The window closed without presenting a frame" }
    println("consumer-check: presented ${result.telemetry.composePresentCount} frame(s) on ${result.adapterName}")
}
