@file:JvmName("DesktopScrollable_desktopKt")

package androidx.compose.foundation.gestures

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.composedcomp.shims.Win32RuntimeHooks

private object Win32ZeroAwtScrollConfig : ScrollConfig {
    override val isSmoothScrollingEnabled: Boolean =
        System.getProperty("compose.scrolling.smooth.enabled") != "false"

    override fun isPreciseWheelScroll(event: PointerEvent): Boolean = false

    override fun Density.calculateMouseWheelScroll(event: PointerEvent, bounds: IntSize): Offset {
        if (event.type == PointerEventType.PanMove) {
            return event.changes.fold(Offset.Zero) { acc, change -> acc + change.panOffset }
        }
        val totalDelta = event.changes.fold(Offset.Zero) { acc, change -> acc + change.scrollDelta }
        val lines = Win32RuntimeHooks.lastWheelScrollLines
        // Windows WHEEL_PAGESCROLL (-1 / 0xFFFFFFFF): scroll by one viewport page per wheel notch
        if (lines == -1) {
            val pageX = bounds.width.toFloat().coerceAtLeast(64f * density)
            val pageY = bounds.height.toFloat().coerceAtLeast(64f * density)
            return Offset(x = -totalDelta.x * pageX, y = -totalDelta.y * pageY)
        }
        val effectiveLines = (if (lines > 0) lines else (Win32RuntimeHooks.wheelScrollLinesProvider?.invoke() ?: 3)).coerceAtLeast(1)
        // WinUI-equivalent line scroll: ~1/20th of viewport per scroll line, inverted for scroll content direction.
        val stepX = (bounds.width / 20f).coerceAtLeast(32f * density) * effectiveLines
        val stepY = (bounds.height / 20f).coerceAtLeast(32f * density) * effectiveLines
        return Offset(x = -totalDelta.x * stepX, y = -totalDelta.y * stepY)
    }
}

internal val LocalScrollConfig: ProvidableCompositionLocal<ScrollConfig> =
    compositionLocalOf { Win32ZeroAwtScrollConfig }

internal fun CompositionLocalConsumerModifierNode.platformScrollConfig(): ScrollConfig =
    currentValueOf(LocalScrollConfig)
