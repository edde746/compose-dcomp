@file:JvmName("PointerIcon_desktopKt")

package androidx.compose.ui.input.pointer

import dev.composedcomp.shims.Win32PointerIcon
import dev.composedcomp.shims.Win32RuntimeHooks

public val pointerIconDefault: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_ARROW)
public val pointerIconCrosshair: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_CROSS)
public val pointerIconText: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_IBEAM)
public val pointerIconHand: PointerIcon = Win32PointerIcon(Win32RuntimeHooks.CURSOR_HAND)
