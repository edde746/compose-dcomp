package androidx.compose.foundation.text.input.internal.selection

import androidx.compose.foundation.internal.nativeClipboardHasText
import androidx.compose.ui.platform.Clipboard

/** Only plain text is supported, so "has a clip" and "has text" are the same question. */
public class ClipboardPasteState(private val clipboard: Clipboard) {
    private var _hasText: Boolean = false

    public val hasText: Boolean get() = _hasText
    public val hasClip: Boolean get() = _hasText

    public suspend fun update() {
        _hasText = clipboard.nativeClipboardHasText()
    }
}
