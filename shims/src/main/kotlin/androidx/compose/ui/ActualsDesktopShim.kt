@file:JvmName("Actuals_desktopKt")

package androidx.compose.ui

import dev.composedcomp.shims.Win32RuntimeHooks
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.CoroutineContext

/**
 * Zero-AWT replacement for CMP 1.13.0 `Actuals_desktopKt.getPostDelayedDispatcher()`.
 *
 * Routes `RectManager` delayed callbacks (CMP-10678) onto our single-threaded Win32 UI
 * dispatcher instead of `org.jetbrains.skiko.SwingDispatcher`, eliminating both AWT EDT
 * startup and cross-thread layout/snapshot races.
 */
public val PostDelayedDispatcher: CoroutineContext
    get() = Win32RuntimeHooks.uiDispatcher ?: Dispatchers.Unconfined
