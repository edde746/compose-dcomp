@file:JvmName("DesktopScrollable_desktopKt")

package androidx.compose.foundation.gestures

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.composedcomp.shims.Win32RuntimeHooks
import kotlin.math.sqrt

/** Same step sizes as upstream `WindowsWinUIConfig` and `LinuxGnomeConfig`. */
internal class Win32ZeroAwtScrollConfig(private val isLinux: Boolean) : ScrollConfig {
    override val isSmoothScrollingEnabled: Boolean =
        System.getProperty("compose.scrolling.smooth.enabled") != "false"

    override fun isPreciseWheelScroll(event: PointerEvent): Boolean = Win32RuntimeHooks.lastWheelIsPrecise

    override fun Density.calculateMouseWheelScroll(event: PointerEvent, bounds: IntSize): Offset =
        wheelScrollPx(event.changes.fold(Offset.Zero) { acc, change -> acc + change.scrollDelta }, bounds)

    fun wheelScrollPx(delta: Offset, bounds: IntSize): Offset {
        if (Win32RuntimeHooks.lastWheelIsPrecise) return -delta * Win32RuntimeHooks.lastWheelNotchPx
        val lines = Win32RuntimeHooks.lastWheelScrollLines
        if (lines == -1) return Offset(-delta.x * bounds.width, -delta.y * bounds.height)
        return Offset(-delta.x * linePx(bounds.width) * lines, -delta.y * linePx(bounds.height) * lines)
    }

    private fun linePx(size: Int): Float = if (isLinux) sqrt(size.toFloat()) else size / 20f
}

internal val LocalScrollConfig: ProvidableCompositionLocal<ScrollConfig> =
    compositionLocalOf { Win32ZeroAwtScrollConfig(System.getProperty("os.name", "").startsWith("Linux")) }

internal fun CompositionLocalConsumerModifierNode.platformScrollConfig(): ScrollConfig =
    currentValueOf(LocalScrollConfig)
