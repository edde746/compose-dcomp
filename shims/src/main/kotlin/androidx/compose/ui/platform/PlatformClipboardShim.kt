@file:JvmName("PlatformClipboard_desktopKt")
@file:Suppress("DEPRECATION")

package androidx.compose.ui.platform

import androidx.compose.ui.text.AnnotatedString
import dev.composedcomp.shims.Win32ClipText
import dev.composedcomp.shims.Win32RuntimeHooks

internal class Win32ShimClipboardManager : ClipboardManager {
    override fun getText(): AnnotatedString? =
        Win32RuntimeHooks.clipboardGetText?.invoke()?.let { AnnotatedString(it) }

    override fun setText(annotatedString: AnnotatedString) {
        Win32RuntimeHooks.clipboardSetText?.invoke(annotatedString.text)
    }

    override fun hasText(): Boolean =
        !Win32RuntimeHooks.clipboardGetText?.invoke().isNullOrEmpty()

    override fun getClip(): ClipEntry? =
        Win32RuntimeHooks.clipboardGetText?.invoke()?.let { ClipEntry(Win32ClipText(it)) }

    override fun setClip(clipEntry: ClipEntry?) {
        val text = when (val native = clipEntry?.nativeClipEntry) {
            is Win32ClipText -> native.text
            is CharSequence -> native.toString()
            else -> ""
        }
        Win32RuntimeHooks.clipboardSetText?.invoke(text)
    }
}

internal class Win32ShimClipboard : Clipboard {
    override suspend fun getClipEntry(): ClipEntry? =
        Win32RuntimeHooks.clipboardGetText?.invoke()?.let { ClipEntry(Win32ClipText(it)) }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val text = when (val native = clipEntry?.nativeClipEntry) {
            is Win32ClipText -> native.text
            is CharSequence -> native.toString()
            else -> ""
        }
        Win32RuntimeHooks.clipboardSetText?.invoke(text)
    }

    override val nativeClipboard: Any
        get() = this
}

public fun createPlatformClipboardManager(): ClipboardManager = Win32ShimClipboardManager()

public fun createPlatformClipboard(): Clipboard = Win32ShimClipboard()
