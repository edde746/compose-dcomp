package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.UnsafeNativeHandleApi

private const val INSET = 40

internal val recoverySuite = listOf(
    HarnessTest("recreateGraphics to software and back", body = ::recreateGraphics),
    HarnessTest("removed device recovers while animating", body = ::deviceRemovedWhileAnimating),
    HarnessTest("removed device recovers while idle", body = ::deviceRemovedWhileIdle),
)

private fun recoveryWindow(
    animate: Boolean,
    allowDebugErrors: Boolean = false,
    drive: suspend DirectCompositionWindowScope.() -> Unit,
) {
    val clock = mutableLongStateOf(0L)
    harnessWindow(allowDebugErrors = allowDebugErrors, content = {
        val synthetic = rememberSyntheticSurface()
        if (animate) LaunchedEffect(Unit) { while (true) withFrameNanos { clock.longValue = it } }
        Box(
            Modifier.fillMaxSize()
                .background(PanelColor)
                .drawBehind { drawCircle(Color.White, radius = 5f + clock.longValue % 7L) },
        ) {
            if (synthetic != null) SyntheticUnderlay(synthetic, Modifier.insetPx(INSET))
        }
    }, drive = drive)
}

private suspend fun DirectCompositionWindowScope.awaitIntact(what: String) {
    awaitPixels(what) { frame ->
        if (!frame.composeMatchesClient()) "Compose content is missing"
        else frame.borderProblem(INSET, INSET, frame.width - INSET, frame.height - INSET)
    }
}

private fun recreateGraphics() = recoveryWindow(animate = false) {
    awaitShown()
    awaitIntact("before recreation")
    val adapter = windowState.adapterName

    awaitNewFrame("a frame on the software adapter") { recreateGraphics(preferWarp = true) }
    check(windowState.isWarpAdapter) { "Still on ${windowState.adapterName} after preferWarp" }
    awaitIntact("on the software adapter")

    awaitNewFrame("a frame on the original adapter") { recreateGraphics(preferWarp = false) }
    check(windowState.adapterName == adapter) { "Came back on ${windowState.adapterName} instead of $adapter" }
    awaitIntact("back on the original adapter")
}

private fun deviceRemovedWhileAnimating() = deviceRemoved(animate = true)

private fun deviceRemovedWhileIdle() = deviceRemoved(animate = false)

@OptIn(UnsafeNativeHandleApi::class)
private fun deviceRemoved(animate: Boolean) {
    windowsOnly()
    // The debug layer reports calls that were in flight when the device went away.
    recoveryWindow(animate, allowDebugErrors = true) {
        awaitShown()
        awaitIntact("before removal")
        val adapter = windowState.adapterName
        var recreated = 0
        addGraphicsLifecycleListener(onAfterRecreate = { recreated++ }).use {
            // Twice: a leaked reference to the first removed device would only show on the second attempt.
            repeat(2) { round ->
                if (!animate) staysTrue("no redraw while idle") { recreated == round }
                Win32.removeDevice(d3d12DeviceHandle)
                eventually("graphics recreation after removal #${round + 1}") { recreated > round }
                check(windowState.adapterName == adapter) { "Fell back from $adapter to ${windowState.adapterName}" }
                awaitIntact("after removal #${round + 1}")
            }
        }
        check(recreated == 2) { "Expected one recreation per removal, got $recreated" }
    }
}
