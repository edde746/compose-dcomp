@file:JvmName("Actuals_desktopKt")

package androidx.compose.ui

import org.jetbrains.skiko.MainUIDispatcher
import kotlin.coroutines.CoroutineContext

/**
 * Zero-AWT replacement for CMP 1.13.0 `Actuals_desktopKt.getPostDelayedDispatcher()`.
 *
 * `RectManager` delayed callbacks (CMP-10678) then run on the UI thread instead of the AWT event thread, which also
 * removes a layout/snapshot race.
 */
public val PostDelayedDispatcher: CoroutineContext
    get() = MainUIDispatcher
