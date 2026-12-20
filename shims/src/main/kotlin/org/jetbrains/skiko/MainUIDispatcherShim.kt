@file:JvmName("MainUIDispatcher_awtKt")

package org.jetbrains.skiko

import dev.composedcomp.shims.Win32RuntimeHooks
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Zero-AWT replacement for `org.jetbrains.skiko.MainUIDispatcher`.
 */
public val MainUIDispatcher: CoroutineDispatcher
    get() = Win32RuntimeHooks.uiDispatcher ?: Dispatchers.Unconfined
