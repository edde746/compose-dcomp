package dev.composedcomp

import androidx.compose.ui.input.pointer.PointerIcon
import dev.composedcomp.shims.Win32PointerIcon
import dev.composedcomp.shims.Win32RuntimeHooks

/**
 * Zero-AWT system cursor tokens mapped directly to Win32 `IDC_*` cursors.
 *
 * Pass any icon here to `Modifier.pointerHoverIcon(...)`.
 */
public object Win32PointerIcons {
    public val Default: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_ARROW)
    public val Text: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_IBEAM)
    public val Hand: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_HAND)
    public val Crosshair: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_CROSS)
    public val Wait: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_WAIT)
    public val ResizeVertical: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_SIZE_NS)
    public val ResizeHorizontal: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_SIZE_WE)
    public val ResizeNwSe: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_SIZE_NWSE)
    public val ResizeNeSw: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_SIZE_NESW)
    public val Move: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_SIZE_ALL)
    public val NotAllowed: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_NO)
    /** Hidden cursor (pointer invisible while hovering over the target). */
    public val None: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_NONE)
}
