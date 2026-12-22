@file:JvmName("PlatformClipboard_desktopKt")
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package androidx.compose.ui.platform

import androidx.compose.ui.text.AnnotatedString
import dev.composedcomp.shims.Win32ClipText
import dev.composedcomp.shims.Win32RuntimeHooks
import dev.composedcomp.shims.plainTextOrNull
import kotlinx.coroutines.withContext

private fun readClipEntry(): ClipEntry? =
    Win32RuntimeHooks.clipboardGetText?.invoke()?.let { ClipEntry(Win32ClipText(it)) }

/** `null` clears the clipboard. */
private fun writeClipEntry(clipEntry: ClipEntry?) {
    val text = if (clipEntry == null) {
        ""
    } else {
        requireNotNull(clipEntry.plainTextOrNull()) {
            "Unsupported ClipEntry payload ${clipEntry.nativeClipEntry::class.java.name}: " +
                "compose-dcomp clipboards hold plain text only. Use ClipEntry(\"text\")."
        }
    }
    Win32RuntimeHooks.clipboardSetText?.invoke(text)
}

/** Runs [block] on the UI thread, or returns `null` when no window exists to own the clipboard. */
private suspend fun <T : Any> onUiThread(block: () -> T?): T? {
    if (Win32RuntimeHooks.isOnUiThread?.invoke() == true) return block()
    val dispatcher = Win32RuntimeHooks.uiDispatcher ?: return null
    return withContext(dispatcher) { block() }
}

internal class Win32ShimClipboardManager : ClipboardManager {
    override fun getText(): AnnotatedString? =
        Win32RuntimeHooks.clipboardGetText?.invoke()?.let { AnnotatedString(it) }

    override fun setText(annotatedString: AnnotatedString) {
        Win32RuntimeHooks.clipboardSetText?.invoke(annotatedString.text)
    }

    override fun hasText(): Boolean = Win32RuntimeHooks.clipboardHasText?.invoke() == true

    override fun getClip(): ClipEntry? = readClipEntry()

    override fun setClip(clipEntry: ClipEntry?) {
        writeClipEntry(clipEntry)
    }
}

internal class Win32ShimClipboard : Clipboard {
    override suspend fun getClipEntry(): ClipEntry? = onUiThread(::readClipEntry)

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        onUiThread { writeClipEntry(clipEntry) }
    }

    override val nativeClipboard: Any
        get() = this
}

public fun createPlatformClipboardManager(): ClipboardManager = Win32ShimClipboardManager()

public fun createPlatformClipboard(): Clipboard = Win32ShimClipboard()
