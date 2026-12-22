package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.testkit.SyntheticSurface
import kotlinx.coroutines.delay

private const val INSET = 40

internal val planesSuite = listOf(
    HarnessTest("underlay fills its slot behind Compose", body = { underlayFillsSlot(preferWarp = false) }),
    HarnessTest("the same on the software adapter", body = { underlayFillsSlot(preferWarp = true) }),
    HarnessTest("overlay is above Compose, clipped and hideable", body = ::overlayClipAndVisibility),
    HarnessTest("a plane without bounds is not shown", body = ::planeWithoutBoundsIsHidden),
    HarnessTest("partly clipped content is cropped, not squashed", body = ::clippedContentIsCropped),
    HarnessTest("content is scaled to the plane bounds", body = ::contentIsScaled),
    HarnessTest("z-order survives creation order and visibility toggles", body = ::zOrder),
    HarnessTest("a hidden plane stays hidden while its producer renders", body = ::hiddenPlaneStaysHidden),
    HarnessTest("closing while the producer thread renders", body = ::closeWhileRendering),
    HarnessTest("attachDxgiSwapChain is rejected on Wayland", body = ::swapChainRejectedOnWayland),
)

private fun underlayFillsSlot(preferWarp: Boolean) {
    val result = harnessWindow(config = harnessConfig(preferWarp = preferWarp), content = {
        val synthetic = rememberSyntheticSurface()
        Box(Modifier.fillMaxSize().background(PanelColor), contentAlignment = Alignment.Center) {
            if (synthetic != null) SyntheticUnderlay(synthetic, Modifier.insetPx(INSET))
            Box(Modifier.size(60.dp).background(Color.White))
        }
    }) {
        awaitShown()
        awaitPixels("underlay in its slot with Compose on top") { frame ->
            val center = frame.rgb(frame.width / 2, frame.height / 2)
            when {
                !frame.composeMatchesClient() -> "the Compose frame does not match the client area"
                center != 0xFFFFFF -> "Compose content over the underlay is #${center.toString(16)}"
                else -> frame.borderProblem(INSET, INSET, frame.width - INSET, frame.height - INSET)
            }
        }
    }
    check(!preferWarp || result.isWarpAdapter) { "preferWarp ran on ${result.adapterName}" }
}

private fun overlayClipAndVisibility() {
    harnessWindow {
        awaitShown()
        withPlane(CompositionPlaneLayer.Overlay, 300, 200) { plane, surface ->
            plane.setBounds(Rect(100f, 100f, 400f, 300f), clipPx = Rect(100f, 100f, 250f, 300f))
            surface.renderFrame(0.4f) // Wayland: size and crop show with the renderer's next commit
            requestCommit()
            awaitPixels("clipped overlay above opaque Compose") { frame ->
                val left = frame.greenShare(Edge.Left, 100, 100, 400, 300, inset = 1)
                val top = frame.greenShare(Edge.Top, 100, 100, 250, 300, inset = 1)
                val beyondClip = frame.greenShare(Edge.Top, 246, 100, 400, 300, inset = 1)
                if (left > 0.9 && top > 0.9 && beyondClip == 0.0) null else "left=$left top=$top beyondClip=$beyondClip"
            }
            plane.isVisible = false
            requestCommit()
            awaitPixels("hidden overlay") { frame ->
                val left = frame.greenShare(Edge.Left, 100, 100, 400, 300, inset = 1)
                if (left == 0.0) null else "left edge still green ($left)"
            }
        }
    }
}

private fun clippedContentIsCropped() {
    harnessWindow(content = {}) {
        awaitShown()
        withPlane(CompositionPlaneLayer.Underlay, 300, 200) { plane, surface ->
            plane.setBounds(Rect(60f, 60f, 360f, 260f), clipPx = Rect(160f, 60f, 360f, 260f))
            surface.renderFrame(0.4f)
            requestCommit()
            awaitPixels("cropped underlay") { frame ->
                val right = frame.greenShare(Edge.Right, 60, 60, 360, 260, inset = 1)
                val top = frame.greenShare(Edge.Top, 160, 60, 360, 260, inset = 1)
                val cut = frame.greenShare(Edge.Left, 160, 60, 360, 260, inset = 1)
                if (right > 0.9 && top > 0.9 && cut < 0.1) null else "right=$right top=$top cutEdge=$cut (green = squashed)"
            }
        }
    }
}

private fun contentIsScaled() {
    harnessWindow(content = {}) {
        awaitShown()
        withPlane(CompositionPlaneLayer.Underlay, 160, 120) { plane, surface ->
            plane.setBounds(Rect(60f, 60f, 380f, 300f))
            surface.renderFrame(0.4f)
            requestCommit()
            awaitPixels("underlay scaled 2x") { frame ->
                // The 4 px border becomes 8 px.
                Edge.entries.firstNotNullOfOrNull { edge ->
                    fun at(inset: Int) = frame.greenShare(edge, 60, 60, 380, 300, inset)
                    val ok = at(1) > 0.9 && at(6) > 0.9 && at(-2) < 0.1 && at(12) < 0.1
                    if (ok) null else "$edge: outside=${at(-2)} 1px=${at(1)} 6px=${at(6)} 12px=${at(12)}"
                }
            }
        }
    }
}

private fun zOrder() {
    val lower = Rect(60f, 60f, 260f, 260f)
    val upper = Rect(160f, 160f, 360f, 360f)

    // In the overlap only the upper plane's left border and never the lower plane's right border may show.
    fun problem(frame: Frame): String? {
        val upperBorder = (170 until 250).count { frame.isGreen(161, it) }
        val lowerBorder = (170 until 250).count { frame.isGreen(258, it) }
        return if (upperBorder >= 72 && lowerBorder <= 8) null else "upperBorder=$upperBorder/80 lowerBorder=$lowerBorder/80"
    }

    harnessWindow(content = {}) {
        awaitShown()
        for ((label, lowerZ, upperZ, createUpperFirst) in listOf(
            ZCase("upper z created first", 0, 10, true),
            ZCase("equal z", 0, 0, false),
        )) {
            val first = createPlane(CompositionPlaneLayer.Underlay, if (createUpperFirst) upperZ else lowerZ)
            val second = createPlane(CompositionPlaneLayer.Underlay, if (createUpperFirst) lowerZ else upperZ)
            val (lowerPlane, upperPlane) = if (createUpperFirst) second to first else first to second
            val lowerSurface = SyntheticSurface.create(this, lowerPlane, 200, 200)
            val upperSurface = SyntheticSurface.create(this, upperPlane, 200, 200)
            lowerSurface.renderFrame(0.2f)
            upperSurface.renderFrame(1.7f)
            lowerPlane.setBounds(lower)
            upperPlane.setBounds(upper)
            requestCommit()
            awaitPixels("$label: initial stacking", problem = ::problem)

            // One border stretch of each plane that the other never covers.
            val exposed = listOf(
                Triple("lower", lowerPlane, { f: Frame -> (70 until 150).count { f.isGreen(61, it) } }),
                Triple("upper", upperPlane, { f: Frame -> (270 until 350).count { f.isGreen(358, it) } }),
            )
            for ((name, plane, borderPixels) in exposed) {
                plane.isVisible = false
                requestCommit()
                awaitPixels("$label: $name plane hidden") { frame ->
                    borderPixels(frame).let { if (it == 0) null else "$it border pixels still visible" }
                }
                plane.isVisible = true
                requestCommit()
                awaitPixels("$label: stacking after re-showing the $name plane") { frame ->
                    if (borderPixels(frame) < 72) "the $name plane is not back" else problem(frame)
                }
            }
            lowerSurface.close()
            upperSurface.close()
            first.close()
            second.close()
        }
    }
}

private data class ZCase(val label: String, val lowerZ: Int, val upperZ: Int, val createUpperFirst: Boolean)

private fun hiddenPlaneStaysHidden() {
    harnessWindow(content = {}) {
        awaitShown()
        withPlane(CompositionPlaneLayer.Underlay, 300, 200) { plane, surface ->
            plane.setBounds(Rect(60f, 60f, 360f, 260f))
            requestCommit()
            val producer = startProducer(surface)
            try {
                awaitPixels("visible underlay") { it.borderProblem(60, 60, 360, 260) }
                plane.isVisible = false
                requestCommit()
                awaitPixels("hidden underlay") { hiddenProblem(it) }
                repeat(5) {
                    val presents = surface.presentCount
                    eventually("the producer to keep rendering") { surface.presentCount > presents + 2 }
                    hiddenProblem(captureWindow())?.let { error("The hidden plane came back: $it") }
                }
                plane.isVisible = true
                requestCommit()
                awaitPixels("re-shown underlay") { it.borderProblem(60, 60, 360, 260) }
            } finally {
                producer.stopAndJoin()
            }
        }
    }
}

private fun planeWithoutBoundsIsHidden() {
    harnessWindow {
        awaitShown()
        withPlane(CompositionPlaneLayer.Overlay, 300, 200) { plane, surface ->
            surface.renderFrame(0.4f)
            requestCommit()
            repeat(5) {
                delay(60L)
                val left = captureWindow().greenShare(Edge.Left, 0, 0, 300, 200, inset = 1)
                check(left == 0.0) { "Shown at the window origin before setBounds (left edge green: $left)" }
            }
            plane.setBounds(Rect(60f, 60f, 360f, 260f))
            surface.renderFrame(0.4f)
            requestCommit()
            awaitPixels("overlay after its first bounds") { it.borderProblem(60, 60, 360, 260) }
        }
    }
}

private fun hiddenProblem(frame: Frame): String? =
    frame.greenShare(Edge.Left, 60, 60, 360, 260, inset = 1).let { if (it == 0.0) null else "left edge green ($it)" }

private fun closeWhileRendering() {
    harnessWindow(content = {}) {
        awaitShown()
        repeat(10) {
            val plane = createPlane(CompositionPlaneLayer.Underlay)
            val surface = SyntheticSurface.create(this, plane, 200, 150)
            plane.setBounds(Rect(10f, 10f, 210f, 160f))
            val producer = startProducer(surface)
            eventually("the producer to render") { surface.presentCount >= 3L }
            surface.close()
            plane.close()
            producer.stopAndJoin()
            requestCommit()
        }
        awaitCommit("a parent commit after the planes are gone") { requestCommit() }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun swapChainRejectedOnWayland() {
    if (isWindows) skip("Wayland only")
    harnessWindow {
        awaitShown()
        createPlane(CompositionPlaneLayer.Underlay).use { plane ->
            val failure = runCatching { plane.attachDxgiSwapChain(0x1000L) }.exceptionOrNull()
            check(failure?.message?.contains("nativeVisualHandle") == true) { "Expected a clear rejection, got $failure" }
        }
    }
}

private suspend fun DirectCompositionWindowScope.withPlane(
    layer: CompositionPlaneLayer,
    widthPx: Int,
    heightPx: Int,
    block: suspend (CompositionPlane, SyntheticSurface) -> Unit,
) {
    createPlane(layer).use { plane ->
        SyntheticSurface.create(this, plane, widthPx, heightPx).use { surface ->
            surface.renderFrame(0.4f)
            block(plane, surface)
        }
    }
}
