package androidx.compose.foundation.text.input.internal.selection

import androidx.compose.foundation.internal.hasText
import androidx.compose.ui.platform.Clipboard

public class ClipboardPasteState(private val clipboard: Clipboard) {
    private var _hasClip: Boolean = false
    private var _hasText: Boolean = false

    public val hasText: Boolean get() = _hasText
    public val hasClip: Boolean get() = _hasClip

    public suspend fun update() {
        val entry = clipboard.getClipEntry()
        _hasClip = entry != null
        _hasText = entry.hasText()
    }
}
