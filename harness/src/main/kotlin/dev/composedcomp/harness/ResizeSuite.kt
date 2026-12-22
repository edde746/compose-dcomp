package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.UnsafeNativeHandleApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

private const val INSET = 40

internal val resizeSuite = listOf(
    HarnessTest("every resize step shows Compose and underlay at the new size", body = ::resizeSteps),
    HarnessTest("screenshots taken mid-resize are never torn", body = ::resizeIsAtomic),
)

// Grows, then shrinks, with no two consecutive sizes equal.
private val sizes = (0..20).map { IntSize(480 + it * 18, 340 + it * 9) }.let { it + it.dropLast(1).reversed() }

/** Compares the underlay with the captured frame's own size, so a surface that lags by one step fails. */
private fun consistencyProblem(frame: Frame): String? =
    if (!frame.composeMatchesClient()) {
        "the Compose frame does not match the ${frame.width}x${frame.height} client area"
    } else {
        frame.borderProblem(INSET, INSET, frame.width - INSET, frame.height - INSET)
    }

@Composable
private fun DirectCompositionWindowScope.ResizeContent() {
    val synthetic = rememberSyntheticSurface()
    Box(Modifier.fillMaxSize().background(PanelColor)) {
        if (synthetic != null) SyntheticUnderlay(synthetic, Modifier.insetPx(INSET))
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun resizeSteps() {
    val result = harnessWindow(content = { ResizeContent() }) {
        awaitShown()
        requireClientSizing()
        awaitPixels("initial frame") { consistencyProblem(it) }
        for (size in sizes) {
            if (isWindows) {
                val frame = Win32.windowRect(nativeSurfaceHandle)
                val client = Win32.clientRect(nativeSurfaceHandle)
                Win32.moveWindow(
                    nativeSurfaceHandle, frame.left, frame.top,
                    size.width + frame.width - client.width, size.height + frame.height - client.height,
                )
            } else {
                windowState.setClientBoundsPx(widthPx = size.width, heightPx = size.height)
            }
            eventually("client size $size") { windowState.sizePx == size }
            awaitPixels("frame at $size", timeoutMs = if (isWindows) 0L else 2_000L) { frame ->
                if (frame.width != size.width || frame.height != size.height) {
                    "captured ${frame.width}x${frame.height}"
                } else {
                    consistencyProblem(frame)
                }
            }
        }
    }
    check(!isWindows || result.telemetry.syncResizeCount >= sizes.size) { "Only ${result.telemetry.syncResizeCount} synchronous resizes" }
}

private fun resizeIsAtomic() {
    if (isWindows) skip("a GDI screen copy is not an atomic view of the compositor")
    harnessWindow(content = { ResizeContent() }) {
        awaitShown()
        requireClientSizing()
        awaitPixels("initial frame") { consistencyProblem(it) }
        coroutineScope {
            val resizer = launch {
                while (true) {
                    for (size in sizes.drop(1)) { // starts where the previous round ended
                        awaitNewFrame("a frame at $size") {
                            windowState.setClientBoundsPx(widthPx = size.width, heightPx = size.height)
                        }
                        yield() // the resize presents synchronously, so nothing above suspends
                    }
                }
            }
            repeat(20) {
                val frame = captureWindow()
                consistencyProblem(frame)?.let { error("Torn frame: $it (capture: ${frame.save("resize-torn")})") }
            }
            resizer.cancel()
        }
    }
}

/** Skips the check when the compositor, not the client, decides window sizes (tiling). */
internal suspend fun DirectCompositionWindowScope.requireClientSizing() {
    if (isWindows) return
    val target = IntSize(windowState.sizePx.width + 30, windowState.sizePx.height + 20)
    windowState.setClientBoundsPx(widthPx = target.width, heightPx = target.height)
    val followed = runCatching { eventually("client-chosen size", 2_000L) { windowState.sizePx == target } }.isSuccess
    if (!followed) skip("the compositor does not let clients choose their size (got ${windowState.sizePx})")
}
