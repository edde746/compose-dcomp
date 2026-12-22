@file:JvmName("ClipboardUtils_desktopKt")

package androidx.compose.foundation.internal

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.text.AnnotatedString
import dev.composedcomp.shims.Win32ClipText
import dev.composedcomp.shims.Win32RuntimeHooks
import dev.composedcomp.shims.plainTextOrNull

public suspend fun ClipEntry.readText(): String? = plainTextOrNull()

public suspend fun ClipEntry.readAnnotatedString(): AnnotatedString? =
    plainTextOrNull()?.let { AnnotatedString(it) }

public fun AnnotatedString?.toClipEntry(): ClipEntry? =
    this?.let { ClipEntry(Win32ClipText(it.text)) }

public fun ClipEntry?.hasAnnotatedString(): Boolean = hasText()

public fun ClipEntry?.hasText(): Boolean = this?.plainTextOrNull() != null

public fun Clipboard.isReadSupported(): Boolean = true

public fun Clipboard.isWriteSupported(): Boolean = true

public fun Clipboard.nativeClipboardHasText(): Boolean =
    Win32RuntimeHooks.clipboardHasText?.invoke() == true
