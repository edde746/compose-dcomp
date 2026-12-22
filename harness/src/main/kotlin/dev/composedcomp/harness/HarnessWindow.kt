package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionCloseReason
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionRunResult
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.FrameTelemetry
import dev.composedcomp.NativeUnderlayPlane
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.runDirectCompositionWindow
import dev.composedcomp.testkit.SyntheticSurface
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

internal const val APP_ID = "dev.composedcomp.harness"

internal val PanelColor = Color(0xFF1A1E2B)

internal fun harnessConfig(
    widthDp: Int = 720,
    heightDp: Int = 460,
    x: Int = 80,
    y: Int = 80,
    decorated: Boolean = true,
    preferWarp: Boolean = false,
): DirectCompositionConfig = DirectCompositionConfig(
    widthDp = widthDp,
    heightDp = heightDp,
    x = x,
    y = y,
    decorated = decorated,
    preferWarp = preferWarp,
    enableDebugLayer = true,
    appId = APP_ID,
    // Captures locate the client area by its corner markers, so chrome must not shift the content.
    autoClientSideDecorations = false,
)

/**
 * Runs one window and [drive]s it from inside. Fails on an exception thrown by [drive], on any exception the host
 * reports, on inactive diagnostics, on graphics API errors and on leaked objects.
 */
@OptIn(UnsafeNativeHandleApi::class)
internal fun harnessWindow(
    state: DirectCompositionWindowState = DirectCompositionWindowState(initialTitle = "compose-dcomp harness"),
    config: DirectCompositionConfig = harnessConfig(),
    allowDebugErrors: Boolean = false,
    isExpectedException: (Throwable) -> Boolean = { false },
    onFramePresented: ((FrameTelemetry) -> Unit)? = null,
    onCloseRequest: (DirectCompositionCloseReason) -> Unit = { state.close() },
    onReady: ((DirectCompositionWindowScope) -> Unit)? = null,
    content: @Composable DirectCompositionWindowScope.() -> Unit = { Box(Modifier.fillMaxSize().background(PanelColor)) },
    drive: suspend DirectCompositionWindowScope.() -> Unit,
): DirectCompositionRunResult {
    val unexpected = CopyOnWriteArrayList<Throwable>()
    var driveFailure: Throwable? = null
    var driveFinished = false

    val result = try {
        runDirectCompositionWindow(
            state = state,
            config = config,
            exceptionHandler = DirectCompositionExceptionHandler { if (!isExpectedException(it)) unexpected += it },
            onFramePresented = onFramePresented,
            onCloseRequest = onCloseRequest,
            onReady = onReady,
        ) {
            // During the first composition, so before the window is shown.
            remember { if (isWindows) Win32.disableTransitions(nativeSurfaceHandle) }
            Box(Modifier.fillMaxSize().cornerMarkers()) { content() }
            LaunchedEffect(Unit) {
                try {
                    drive()
                    driveFinished = true
                } catch (t: Throwable) {
                    currentCoroutineContext().ensureActive()
                    driveFailure = t
                } finally {
                    windowState.close()
                }
            }
        }
    } finally {
        if (isWindows) Win32.hideBackdrop()
    }

    unexpected.firstOrNull()?.let { throw AssertionError("The host reported an uncaught UI exception", it) }
    driveFailure?.let { throw it }
    check(driveFinished) { "The window closed before the check finished" }
    result.requireClean(allowDebugErrors)
    return result
}

internal fun DirectCompositionRunResult.requireClean(allowDebugErrors: Boolean = false) {
    val d = checkNotNull(diagnostics) { "enableDebugLayer was set but the result has no diagnostics" }
    check(d.debugLayerActive) { "Graphics debug layer is not active (Windows: install the Graphics Tools feature)" }
    check(allowDebugErrors || d.debugErrorCount == 0) { "Graphics debug layer reported ${d.debugErrorCount} errors" }
    checkNotNull(d.liveObjectCount) { "Leaks cannot be counted (Windows: install the Graphics Tools feature)" }
    check(d.liveObjectCount == 0) { "${d.liveObjectCount} graphics objects leaked" }
}

/** Waits until [condition] holds and fails with [what] after [timeoutMs]. */
internal suspend fun eventually(what: String, timeoutMs: Long = 5_000L, condition: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (!condition()) {
        check(System.nanoTime() < deadline) { "Timed out after ${timeoutMs}ms waiting for: $what" }
        delay(5L)
    }
}

/** Fails if [condition] stops holding during a short observation window; for "must not happen" checks. */
internal suspend fun staysTrue(what: String, forMs: Long = 250L, condition: () -> Boolean) {
    val deadline = System.nanoTime() + forMs * 1_000_000L
    while (System.nanoTime() < deadline) {
        check(condition()) { "No longer true: $what" }
        delay(5L)
    }
}

internal suspend fun DirectCompositionWindowScope.awaitShown() {
    eventually("the first visible frame") { windowState.isVisible && windowState.telemetry.composePresentCount > 0L }
}

/** Runs [trigger] and returns the first parent commit after it that matches [predicate]. */
internal suspend fun DirectCompositionWindowScope.awaitCommit(
    what: String,
    predicate: (FrameTelemetry) -> Boolean = { true },
    trigger: () -> Unit,
): FrameTelemetry {
    var seen: FrameTelemetry? = null
    return addOnFramePresentedListener { if (seen == null && predicate(it)) seen = it }.use {
        trigger()
        eventually(what) { seen != null }
        seen!!
    }
}

/** Runs [trigger], which must cause a new Compose frame. */
internal suspend fun DirectCompositionWindowScope.awaitNewFrame(what: String, trigger: () -> Unit): FrameTelemetry {
    val before = windowState.telemetry.composePresentCount
    return awaitCommit(what, { it.composePresentCount > before }, trigger)
}

/** Magenta blocks in the top-left and bottom-right window corners, drawn over everything else in Compose. */
private fun Modifier.cornerMarkers(): Modifier = drawWithContent {
    drawContent()
    val block = Size(MARKER_PX.toFloat(), MARKER_PX.toFloat())
    drawRect(MarkerColor, Offset.Zero, block)
    drawRect(MarkerColor, Offset(size.width - MARKER_PX, size.height - MARKER_PX), block)
}

internal class SyntheticPlane(val plane: CompositionPlane, val surface: SyntheticSurface)

/** A plane with a [SyntheticSurface] attached; [animate] adds a ~60 fps producer thread. */
@Composable
internal fun DirectCompositionWindowScope.rememberSyntheticSurface(
    widthPx: Int = 320,
    heightPx: Int = 240,
    layer: CompositionPlaneLayer = CompositionPlaneLayer.Underlay,
    zOrder: Int = 0,
    animate: Boolean = false,
): SyntheticPlane? {
    var current by remember { mutableStateOf<SyntheticPlane?>(null) }
    DisposableEffect(Unit) {
        val plane = createPlane(layer, zOrder)
        val surface = SyntheticSurface.create(this@rememberSyntheticSurface, plane, widthPx, heightPx)
        surface.renderFrame(0.6f)
        current = SyntheticPlane(plane, surface)
        val producer = if (animate) startProducer(surface) else null
        onDispose {
            producer?.stopAndJoin()
            current = null
            surface.close()
            plane.close()
        }
    }
    return current
}

/** Lays out [synthetic] with content rendered at the slot's exact pixel size. */
@Composable
internal fun SyntheticUnderlay(synthetic: SyntheticPlane, modifier: Modifier) {
    NativeUnderlayPlane(
        plane = synthetic.plane,
        modifier = modifier,
        onBoundsPxChanged = {
            synthetic.surface.resize(it.width.roundToInt().coerceAtLeast(1), it.height.roundToInt().coerceAtLeast(1))
        },
    )
}

internal fun startProducer(surface: SyntheticSurface): Thread = Thread({
    val start = System.nanoTime()
    try {
        while (true) {
            surface.renderFrame((System.nanoTime() - start) / 1e9f)
            Thread.sleep(16L)
        }
    } catch (_: InterruptedException) {
        // stopAndJoin()
    }
}, "synthetic-producer").apply {
    isDaemon = true
    start()
}

internal fun Thread.stopAndJoin() {
    interrupt()
    join()
}

/** Insets the slot by an exact number of physical pixels, so pixel checks need no DPI rounding rules. */
internal fun Modifier.insetPx(px: Int): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(
        Constraints.fixed(
            (constraints.maxWidth - 2 * px).coerceAtLeast(0),
            (constraints.maxHeight - 2 * px).coerceAtLeast(0),
        ),
    )
    layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(px, px) }
}
