@file:JvmName("ClipboardUtils_desktopKt")

package androidx.compose.foundation.internal

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.text.AnnotatedString
import dev.composedcomp.shims.Win32ClipText
import dev.composedcomp.shims.Win32RuntimeHooks

private fun extractText(clipEntry: ClipEntry): String? = when (val native = clipEntry.nativeClipEntry) {
    is Win32ClipText -> native.text
    is CharSequence -> native.toString()
    else -> null
}

public suspend fun ClipEntry.readText(): String? = extractText(this)

public suspend fun ClipEntry.readAnnotatedString(): AnnotatedString? =
    extractText(this)?.let { AnnotatedString(it) }

public fun AnnotatedString?.toClipEntry(): ClipEntry? =
    this?.let { ClipEntry(Win32ClipText(it.text)) }

public fun ClipEntry?.hasAnnotatedString(): Boolean = this != null && extractText(this) != null

public fun ClipEntry?.hasText(): Boolean = this != null && extractText(this) != null

public fun Clipboard.isReadSupported(): Boolean = true

public fun Clipboard.isWriteSupported(): Boolean = true

public fun Clipboard.nativeClipboardHasText(): Boolean =
    !Win32RuntimeHooks.clipboardGetText?.invoke().isNullOrEmpty()
