package dev.composedcomp.internal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.EditProcessor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextEditingScope
import androidx.compose.ui.text.input.TextEditorState
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalComposeUiApi::class)
class NativeImeControllerTest {

    private class FakeImeBackend : NativeImeBackend {
        val enabledCalls = mutableListOf<Pair<Boolean, Int>>()
        val cursorRects = mutableListOf<List<Int>>()
        val surroundingCalls = mutableListOf<SurroundingSnippet>()
        var resetCount = 0

        override fun setImeEnabled(enabled: Boolean, purpose: Int) {
            enabledCalls.add(enabled to purpose)
        }

        override fun setImeCursorRect(xPx: Int, yPx: Int, widthPx: Int, heightPx: Int) {
            cursorRects.add(listOf(xPx, yPx, widthPx, heightPx))
        }

        override fun resetIme() {
            resetCount++
        }

        override fun setImeSurroundingText(text: String, cursorUtf16: Int, anchorUtf16: Int) {
            surroundingCalls.add(SurroundingSnippet(text, cursorUtf16, anchorUtf16))
        }
    }

    /** In-memory Compose TextField2 model matching Compose's TextFieldBuffer semantics. */
    private class FakeModernField(
        initialText: String = "",
        initialSelection: TextRange = TextRange(initialText.length),
        override val imeOptions: ImeOptions = ImeOptions.Default,
        initialRect: Rect = Rect(120f, 80f, 122f, 104f),
    ) : PlatformTextInputMethodRequest {
        private var textState by mutableStateOf(initialText)
        private var selectionState by mutableStateOf(initialSelection)
        private var compositionState by mutableStateOf<TextRange?>(null)
        var focusedRect by mutableStateOf(initialRect)

        val text: String get() = textState
        val selection: TextRange get() = selectionState
        val composition: TextRange? get() = compositionState

        fun clearCompositionExternally() {
            compositionState = null
            Snapshot.sendApplyNotifications()
        }

        private val editorStateImpl = object : TextEditorState {
            override val selection: TextRange get() = selectionState
            override val composition: TextRange? get() = compositionState
            override val text: String get() = textState
            override val length: Int get() = textState.length
            override fun get(index: Int): Char = textState[index]
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
                textState.subSequence(startIndex, endIndex)
        }

        @Deprecated("Legacy")
        override val value: () -> TextFieldValue = { TextFieldValue(textState, selectionState, compositionState) }
        override val state: TextEditorState get() = editorStateImpl
        @Deprecated("Legacy")
        override val onEditCommand: (List<EditCommand>) -> Unit = {}
        override val onImeAction: ((ImeAction) -> Unit)? = null
        override val textLayoutResult: () -> TextLayoutResult? = { null }
        override val focusedRectInRoot: () -> Rect? = { focusedRect }
        override val textFieldRectInRoot: () -> Rect? = { focusedRect }
        override val textClippingRectInRoot: () -> Rect? = { focusedRect }
        override val unclippedTextOffsetInRoot: () -> Offset? = { focusedRect.topLeft }

        override val editText: (TextEditingScope.() -> Unit) -> Unit = { block ->
            val sb = StringBuilder(textState)
            var selStart = selectionState.start
            var selEnd = selectionState.end
            var comp: TextRange? = compositionState

            val scope = object : TextEditingScope {
                override fun deleteSurroundingTextInCodePoints(lengthBeforeCursor: Int, lengthAfterCursor: Int) {
                    val sMin = minOf(selStart, selEnd)
                    val sMax = maxOf(selStart, selEnd)
                    var afterPos = sMax
                    var cp = 0
                    while (cp < lengthAfterCursor && afterPos < sb.length) {
                        if (afterPos + 1 < sb.length &&
                            Character.isHighSurrogate(sb[afterPos]) &&
                            Character.isLowSurrogate(sb[afterPos + 1])
                        ) {
                            afterPos += 2
                        } else {
                            afterPos++
                        }
                        cp++
                    }
                    if (afterPos > sMax) sb.delete(sMax, afterPos)

                    var beforePos = sMin
                    cp = 0
                    while (cp < lengthBeforeCursor && beforePos > 0) {
                        beforePos--
                        if (beforePos > 0 &&
                            Character.isLowSurrogate(sb[beforePos]) &&
                            Character.isHighSurrogate(sb[beforePos - 1])
                        ) {
                            beforePos--
                        }
                        cp++
                    }
                    if (sMin > beforePos) {
                        val removed = sMin - beforePos
                        sb.delete(beforePos, sMin)
                        selStart = beforePos
                        selEnd = (sMax - removed).coerceIn(0, sb.length)
                    }
                    comp = null
                }

                override fun setSelection(start: Int, end: Int) {
                    selStart = start.coerceIn(0, sb.length)
                    selEnd = end.coerceIn(0, sb.length)
                }

                override fun commitText(text: CharSequence, newCursorPosition: Int) {
                    val str = text.toString()
                    val start = comp?.min ?: minOf(selStart, selEnd)
                    val end = comp?.max ?: maxOf(selStart, selEnd)
                    sb.replace(start, end, str)
                    comp = null
                    val cursor = if (newCursorPosition > 0) start + str.length + newCursorPosition - 1 else start + newCursorPosition
                    val c = cursor.coerceIn(0, sb.length)
                    selStart = c
                    selEnd = c
                }

                override fun setComposingRegion(start: Int, end: Int) {
                    comp = TextRange(start.coerceIn(0, sb.length), end.coerceIn(0, sb.length))
                }

                override fun setComposingText(text: CharSequence, newCursorPosition: Int) {
                    val str = text.toString()
                    val start = comp?.min ?: minOf(selStart, selEnd)
                    val end = comp?.max ?: maxOf(selStart, selEnd)
                    sb.replace(start, end, str)
                    comp = if (str.isNotEmpty()) TextRange(start, start + str.length) else null
                    val cursor = if (newCursorPosition > 0) start + str.length + newCursorPosition - 1 else start + newCursorPosition
                    val c = cursor.coerceIn(0, sb.length)
                    selStart = c
                    selEnd = c
                }

                override fun finishComposingText() {
                    comp = null
                }
            }
            scope.block()
            textState = sb.toString()
            selectionState = TextRange(selStart, selEnd)
            compositionState = comp
            Snapshot.sendApplyNotifications()
        }
    }

    @Test
    fun `modern TextField2 handles Chinese Japanese Korean CJK composition commit and cancel cleanly`() = runBlocking {
        val backend = FakeImeBackend()
        var dirtyCount = 0
        val controller = NativeImeController(backend, onCompositionDirty = { dirtyCount++ })
        val field = FakeModernField(initialText = "Hi ")

        val job = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(field) }
        try {
            yield()
            assertTrue(controller.isSessionActive)
            assertEquals(listOf(true to DcompAbi.IME_PURPOSE_NORMAL), backend.enabledCalls)
            assertEquals(listOf(listOf(120, 80, 2, 24)), backend.cursorRects)

            // 1. Chinese Pinyin preedit -> candidate update -> commit -> trailing WM_IME_ENDCOMPOSITION must NOT erase commit
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "ni'hao", 6, 6)
            assertEquals("Hi ni'hao", field.text)
            assertEquals(TextRange(3, 9), field.composition)

            controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "你好", 2, 2)
            assertEquals("Hi 你好", field.text)
            assertEquals(TextRange(3, 5), field.composition)

            controller.onNativeImeEvent(DcompAbi.IME_EVENT_COMMIT, "你好世界", -1, -1)
            assertEquals("Hi 你好世界", field.text)
            assertNull(field.composition)
            assertEquals(TextRange(7, 7), field.selection)

            controller.onNativeImeEvent(DcompAbi.IME_EVENT_END, "", -1, -1)
            assertEquals("Hi 你好世界", field.text)

            // 2. Japanese multi-clause preedit with mid-preedit caret + simultaneous clause commit & remaining preedit
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "にほんご", 2, 2)
            assertEquals("Hi 你好世界にほんご", field.text)
            assertEquals(TextRange(7, 11), field.composition)
            assertEquals(TextRange(9, 9), field.selection)

            controller.onNativeImeEvent(DcompAbi.IME_EVENT_COMMIT, "日本", -1, -1)
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "ご", 1, 1)
            assertEquals("Hi 你好世界日本ご", field.text)
            assertEquals(TextRange(9, 10), field.composition)

            // 3. Cancel uncommitted preedit via direct END (e.g. Escape / focus leave)
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_END, "", -1, -1)
            assertEquals("Hi 你好世界日本", field.text)
            assertNull(field.composition)

            // 4. Korean Hangul jamo -> syllable -> empty preedit cancel -> commit
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "ㅎ", 1, 1)
            assertEquals("Hi 你好世界日本ㅎ", field.text)
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "한", 1, 1)
            assertEquals("Hi 你好世界日本한", field.text)
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "", -1, -1)
            assertEquals("Hi 你好世界日本", field.text)
            assertNull(field.composition)
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_COMMIT, "한글", -1, -1)
            assertEquals("Hi 你好世界日本한글", field.text)

            // 5. Supplementary CJK Extension B surrogate pair + DELETE_SURROUND
            val extB = "\uD840\uDC00" // U+20000 (2 UTF-16 code units, 1 code point)
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_COMMIT, extB, -1, -1)
            assertEquals("Hi 你好世界日本한글$extB", field.text)
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_DELETE_SURROUND, "", 2, 0)
            assertEquals("Hi 你好世界日本한글", field.text)

            // 6. Cursor rect move forwards updated rect; identical rect is deduplicated
            field.focusedRect = Rect(200f, 140f, 202f, 168f)
            Snapshot.sendApplyNotifications()
            yield()
            assertEquals(listOf(200, 140, 2, 28), backend.cursorRects.last())

            // 7. External composition clear resets OS IME (while internal IME edits did not!)
            assertEquals(0, backend.resetCount)
            controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "かな", 2, 2)
            yield()
            assertEquals(0, backend.resetCount)
            field.clearCompositionExternally()
            yield()
            assertEquals(1, backend.resetCount)
            assertTrue(dirtyCount > 0)
        } finally {
            job.cancelAndJoin()
        }

        assertFalse(controller.isSessionActive)
        assertEquals(false to DcompAbi.IME_PURPOSE_NORMAL, backend.enabledCalls.last())
    }

    @Test
    fun `legacy PlatformTextInputService handles CJK composition commit cancel and delete surrounding`() {
        val backend = FakeImeBackend()
        val controller = NativeImeController(backend)
        val processor = EditProcessor()
        var currentValue = TextFieldValue("A", TextRange(1))
        processor.reset(currentValue, null)

        fun applyCommands(cmds: List<EditCommand>) {
            currentValue = processor.apply(cmds)
            controller.legacyTextInputService.updateState(null, currentValue)
        }

        controller.legacyTextInputService.startInput(
            value = currentValue,
            imeOptions = ImeOptions(keyboardType = KeyboardType.Text),
            onEditCommand = ::applyCommands,
            onImeActionPerformed = {},
        )
        assertEquals(listOf(true to DcompAbi.IME_PURPOSE_NORMAL), backend.enabledCalls)

        controller.legacyTextInputService.notifyFocusedRect(Rect(50f, 60f, 52f, 84f))
        assertEquals(listOf(listOf(50, 60, 2, 24)), backend.cursorRects)

        controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "かんじ", 2, 2)
        assertEquals("Aかんじ", currentValue.text)
        assertEquals(TextRange(1, 4), currentValue.composition)
        assertEquals(TextRange(3, 3), currentValue.selection)

        controller.onNativeImeEvent(DcompAbi.IME_EVENT_COMMIT, "漢字", -1, -1)
        assertEquals("A漢字", currentValue.text)
        assertNull(currentValue.composition)

        controller.onNativeImeEvent(DcompAbi.IME_EVENT_END, "", -1, -1)
        assertEquals("A漢字", currentValue.text)

        controller.onNativeImeEvent(DcompAbi.IME_EVENT_PREEDIT, "てすと", 3, 3)
        assertEquals("A漢字てすと", currentValue.text)
        controller.onNativeImeEvent(DcompAbi.IME_EVENT_END, "", -1, -1)
        assertEquals("A漢字", currentValue.text)

        controller.onNativeImeEvent(DcompAbi.IME_EVENT_DELETE_SURROUND, "", 1, 0)
        assertEquals("A漢", currentValue.text)

        controller.legacyTextInputService.stopInput()
        assertEquals(false to DcompAbi.IME_PURPOSE_NORMAL, backend.enabledCalls.last())
    }

    @Test
    fun `password keyboard type maps to IME_PURPOSE_PASSWORD and surrounding snippet never splits surrogate pairs`() {
        assertEquals(DcompAbi.IME_PURPOSE_PASSWORD, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Password)))
        assertEquals(DcompAbi.IME_PURPOSE_PASSWORD, mapImePurpose(ImeOptions(keyboardType = KeyboardType.NumberPassword)))
        assertEquals(DcompAbi.IME_PURPOSE_NUMBER, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Number)))
        assertEquals(DcompAbi.IME_PURPOSE_EMAIL, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Email)))
        assertEquals(DcompAbi.IME_PURPOSE_URL, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Uri)))
        assertEquals(DcompAbi.IME_PURPOSE_PHONE, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Phone)))

        val extB = "\uD840\uDC00"
        val big = extB.repeat(100)
        val snippet = extractSurroundingSnippet(big, TextRange(100, 100), maxHalfChars = 5)
        assertFalse(Character.isLowSurrogate(snippet.text.first()))
        assertFalse(Character.isHighSurrogate(snippet.text.last()))
        assertEquals(0, snippet.text.length % 2)
        assertEquals(snippet.cursorUtf16, snippet.anchorUtf16)
        assertTrue(snippet.cursorUtf16 in 0..snippet.text.length)
    }
}
