@file:JvmName("TextFieldKeyInput_desktopKt")

package androidx.compose.foundation.text

import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint

private fun isPrintableCodePoint(cp: Int): Boolean {
    if (cp <= 0 || cp == 0xFFFF || cp == 0x7F) return false
    // Reject unpaired UTF-16 surrogates
    if (cp in 0xD800..0xDFFF) return false
    if (Character.isISOControl(cp)) return false
    if (cp <= 0xFFFF) {
        val block = Character.UnicodeBlock.of(cp.toChar())
        if (block == null || block == Character.UnicodeBlock.SPECIALS) return false
    }
    return true
}

/**
 * Zero-AWT replacement for `TextFieldKeyInput_desktopKt.isTypedEvent-ZmokQxo`.
 * Recognizes printable WM_CHAR events dispatched as [KeyEventType.Unknown] with a non-zero [utf16CodePoint],
 * excluding Alt/Ctrl/Meta shortcut combinations.
 */
public val KeyEvent.isTypedEvent: Boolean
    get() = type == KeyEventType.Unknown &&
        !isMetaPressed &&
        !(isAltPressed && !isCtrlPressed) &&
        !(isCtrlPressed && !isAltPressed) &&
        isPrintableCodePoint(utf16CodePoint)
