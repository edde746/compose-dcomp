package dev.composedcomp.harness

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.runDirectCompositionWindow
import dev.composedcomp.testkit.SyntheticSurface
import kotlinx.coroutines.delay

private const val FRAMES_BEFORE_SHOW = 8
private const val CLOSED_UNDERLAYS = 12
private const val MINIMIZED_UNDERLAYS = 4

/**
 * A producer that renders while its window is hidden or minimized. With software rendering the compositor may take none
 * of its buffers then, and waiting for one hung the UI thread before the window ever showed. A hang is the child's
 * timeout.
 */
internal val warpSuite = listOf(
    HarnessTest("an underlay rendered before the window shows appears with it") { warpProbe("probe-warp-preshow") },
    HarnessTest("underlays closed before the window shows are released") { warpProbe("probe-warp-preshow-close") },
    HarnessTest("underlays of a minimized window are released") { warpProbe("probe-warp-minimized-close") },
    HarnessTest("underlays of a minimized window present once it is restored") { warpProbe("probe-warp-minimized-restore") },
)

private fun warpProbe(name: String) {
    windowsOnly()
    runHarnessChild(name, timeoutSeconds = 30L).requireSuccess()
}

/** Holds a reference to every swap chain, so the probe can tell when the underlays' own ones are gone. */
private class SwapChains {
    private val pointers = mutableListOf<Long>()

    fun add(swapChain: Long) {
        Win32.comAddRef(swapChain)
        pointers += swapChain
    }

    fun requireReleased() {
        val deadline = System.nanoTime() + 5_000_000_000L
        for ((i, pointer) in pointers.withIndex()) {
            while (true) {
                Win32.comAddRef(pointer)
                val others = Win32.comRelease(pointer) - 1
                if (others == 0) break
                check(System.nanoTime() < deadline) { "Underlay $i of ${pointers.size} still has $others references to its swap chain" }
                Thread.sleep(50L)
            }
            Win32.comRelease(pointer)
        }
    }
}

private class Underlay(val plane: CompositionPlane, val surface: SyntheticSurface)

/** Creates an underlay during the first composition, before the window shows, and renders into it as a producer would. */
@OptIn(UnsafeNativeHandleApi::class)
private fun DirectCompositionWindowScope.underlayBeforeShow(swapChains: SwapChains, zOrder: Int = 0): Underlay {
    val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder)
    val surface = SyntheticSurface.create(this, plane, 320, 240)
    swapChains.add(surface.swapChainHandle)
    repeat(FRAMES_BEFORE_SHOW) {
        surface.renderFrame(it * 0.05f)
        Thread.sleep(20L)
    }
    check(!Win32.isVisible(nativeSurfaceHandle)) { "The window was already visible" }
    check(surface.presentCount == 0L) { "${surface.presentCount} frames presented into a hidden window" }
    return Underlay(plane, surface)
}

private fun warpWindow(
    state: DirectCompositionWindowState = DirectCompositionWindowState(),
    content: @Composable DirectCompositionWindowScope.() -> Unit,
) {
    var failure: Throwable? = null
    val result = runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(widthDp = 480, heightDp = 320, preferWarp = true),
        exceptionHandler = DirectCompositionExceptionHandler { failure = it },
        content = content,
    )
    failure?.let { throw it }
    check(result.isWarpAdapter) { "Ran on ${result.adapterName} instead of the software adapter" }
}

@OptIn(UnsafeNativeHandleApi::class)
internal fun runWarpPreShowProbe() {
    val swapChains = SwapChains()
    var finished = false
    warpWindow {
        val underlays = mutableListOf<Underlay>()
        DisposableEffect(Unit) {
            val underlay = underlayBeforeShow(swapChains)
            underlay.surface.resize(400, 300)
            underlays += underlay
            onDispose {
                underlay.plane.close()
                underlay.surface.close()
            }
        }
        LaunchedEffect(Unit) {
            val surface = underlays.single().surface
            eventually("the window to show") { Win32.isVisible(nativeSurfaceHandle) }
            eventually("the resize made before the show, with no further frame") {
                Win32.swapChainSize(surface.swapChainHandle) == (400 to 300)
            }
            val before = surface.presentCount
            eventually("a frame after the show") {
                surface.renderFrame(1f)
                surface.presentCount > before
            }
            finished = true
            windowState.close()
        }
        Box(Modifier.fillMaxSize())
    }
    check(finished) { "The window closed before the check finished" }
    swapChains.requireReleased()
}

@OptIn(UnsafeNativeHandleApi::class)
internal fun runWarpPreShowCloseProbe() {
    val swapChains = SwapChains()
    var visibleAtClose: Boolean? = null
    var closeMs = 0L
    warpWindow {
        DisposableEffect(Unit) {
            val hwnd = nativeSurfaceHandle
            val underlays = List(CLOSED_UNDERLAYS) { underlayBeforeShow(swapChains, zOrder = it) }
            windowState.close()
            onDispose {
                visibleAtClose = Win32.isVisible(hwnd)
                val start = System.nanoTime()
                underlays.forEach { it.surface.close() }
                closeMs = (System.nanoTime() - start) / 1_000_000L
                underlays.forEach { it.plane.close() }
            }
        }
        Box(Modifier.fillMaxSize())
    }
    check(visibleAtClose == false) { "The window was shown (visible at close: $visibleAtClose)" }
    check(closeMs <= 1_000L) { "Closing $CLOSED_UNDERLAYS underlays waited $closeMs ms for their queues" }
    swapChains.requireReleased()
}

@OptIn(UnsafeNativeHandleApi::class)
internal fun runWarpMinimizedProbe(restore: Boolean) {
    val swapChains = SwapChains()
    var finished = false
    warpWindow(DirectCompositionWindowState(initialPlacementMode = WindowPlacementMode.Minimized)) {
        val underlays = mutableListOf<Underlay>()
        DisposableEffect(Unit) {
            repeat(MINIMIZED_UNDERLAYS) { underlays += underlayBeforeShow(swapChains, zOrder = it) }
            onDispose {
                underlays.forEach { it.surface.close() }
                underlays.forEach { it.plane.close() }
            }
        }
        LaunchedEffect(Unit) {
            fun presents() = underlays.sumOf { it.surface.presentCount }
            eventually("the window to show") { Win32.isVisible(nativeSurfaceHandle) }
            check(Win32.isIconic(nativeSurfaceHandle)) { "The window did not start minimized" }
            staysTrue("nothing presented while minimized", 500L) { presents() == 0L }
            if (restore) {
                windowState.placementMode = WindowPlacementMode.Normal
                eventually("every underlay's pending frame, with no further call") { underlays.all { it.surface.presentCount > 0L } }
                windowState.isVisible = false
                eventually("the window to hide") { !Win32.isVisible(nativeSurfaceHandle) }
                delay(100L)
                val before = presents()
                underlays.forEach { it.surface.renderFrame(2f) }
                staysTrue("nothing presented while hidden", 500L) { presents() == before }
            }
            finished = true
            windowState.close()
        }
        Box(Modifier.fillMaxSize())
    }
    check(finished) { "The window closed before the check finished" }
    swapChains.requireReleased()
}
