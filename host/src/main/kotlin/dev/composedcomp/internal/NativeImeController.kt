package dev.composedcomp.internal

import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.PlatformTextInputService
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.SetSelectionCommand
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal interface NativeImeBackend {
    fun setImeEnabled(enabled: Boolean, purpose: Int)
    fun setImeCursorRect(xPx: Int, yPx: Int, widthPx: Int, heightPx: Int)
    fun resetIme()
    fun setImeSurroundingText(text: String, cursorUtf16: Int, anchorUtf16: Int)
}

internal data class SurroundingSnippet(
    val text: String,
    val cursorUtf16: Int,
    val anchorUtf16: Int,
)

internal fun mapImePurpose(imeOptions: ImeOptions): Int = when (imeOptions.keyboardType) {
    KeyboardType.Password, KeyboardType.NumberPassword -> DcompAbi.IME_PURPOSE_PASSWORD
    KeyboardType.Number, KeyboardType.Decimal -> DcompAbi.IME_PURPOSE_NUMBER
    KeyboardType.Email -> DcompAbi.IME_PURPOSE_EMAIL
    KeyboardType.Uri -> DcompAbi.IME_PURPOSE_URL
    KeyboardType.Phone -> DcompAbi.IME_PURPOSE_PHONE
    else -> DcompAbi.IME_PURPOSE_NORMAL
}

internal fun extractSurroundingSnippet(
    fullText: CharSequence,
    selection: TextRange,
    maxHalfChars: Int = 512,
): SurroundingSnippet {
    val len = fullText.length
    if (len == 0) return SurroundingSnippet("", 0, 0)
    val selStart = selection.start.coerceIn(0, len)
    val selEnd = selection.end.coerceIn(0, len)
    val selMin = minOf(selStart, selEnd)
    val selMax = maxOf(selStart, selEnd)

    var winStart = (selMin - maxHalfChars).coerceAtLeast(0)
    var winEnd = (selMax + maxHalfChars).coerceAtMost(len)
    // Never split a UTF-16 surrogate pair at either window edge
    if (winStart > 0 && winStart < len && Character.isLowSurrogate(fullText[winStart]) &&
        Character.isHighSurrogate(fullText[winStart - 1])
    ) {
        winStart--
    }
    if (winEnd > winStart && winEnd < len && Character.isLowSurrogate(fullText[winEnd]) &&
        Character.isHighSurrogate(fullText[winEnd - 1])
    ) {
        winEnd++
    }
    val snippet = fullText.subSequence(winStart, winEnd).toString()
    val cursor = (selEnd - winStart).coerceIn(0, snippet.length)
    val anchor = (selStart - winStart).coerceIn(0, snippet.length)
    return SurroundingSnippet(snippet, cursor, anchor)
}

internal fun utf16SurroundingCountsToCodePoints(
    text: CharSequence,
    selection: TextRange,
    beforeUtf16: Int,
    afterUtf16: Int,
): Pair<Int, Int> {
    val len = text.length
    val selMin = selection.min.coerceIn(0, len)
    val selMax = selection.max.coerceIn(0, len)
    val beforeStart = (selMin - beforeUtf16.coerceAtLeast(0)).coerceAtLeast(0)
    val afterEnd = (selMax + afterUtf16.coerceAtLeast(0)).coerceAtMost(len)
    val beforeCp = if (selMin > beforeStart) Character.codePointCount(text, beforeStart, selMin) else 0
    val afterCp = if (afterEnd > selMax) Character.codePointCount(text, selMax, afterEnd) else 0
    return beforeCp to afterCp
}

/**
 * Bridges native OS IME events (Windows IMM32 / Linux Wayland `zwp_text_input_v3`) to both
 * modern Compose `BasicTextField(TextFieldState)` ([startInputMethod]) and legacy
 * `BasicTextField(TextFieldValue)` / Material `TextField` ([legacyTextInputService]),
 * with zero AWT dependencies.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal class NativeImeController(
    private val backend: NativeImeBackend,
    private val onCompositionDirty: () -> Unit = {},
) {
    private sealed interface ActiveSession {
        var hasActivePreedit: Boolean
        var inImeEdit: Boolean

        class Modern(val request: PlatformTextInputMethodRequest) : ActiveSession {
            override var hasActivePreedit: Boolean = false
            override var inImeEdit: Boolean = false
        }

        class Legacy(
            var value: TextFieldValue,
            val onEditCommand: (List<EditCommand>) -> Unit,
        ) : ActiveSession {
            override var hasActivePreedit: Boolean = false
            override var inImeEdit: Boolean = false
        }
    }

    private var activeSession: ActiveSession? = null
    private var lastRect: IntArray? = null
    private var lastSurrounding: SurroundingSnippet? = null

    val isSessionActive: Boolean
        get() = activeSession != null

    private fun clearCaches() {
        lastRect = null
        lastSurrounding = null
    }

    private fun pushCursorRect(rect: Rect?) {
        if (rect == null || !rect.isFinite) return
        val x = rect.left.roundToInt()
        val y = rect.top.roundToInt()
        val w = rect.width.roundToInt().coerceAtLeast(1)
        val h = rect.height.roundToInt().coerceAtLeast(1)
        val prev = lastRect
        if (prev != null && prev[0] == x && prev[1] == y && prev[2] == w && prev[3] == h) return
        lastRect = intArrayOf(x, y, w, h)
        backend.setImeCursorRect(x, y, w, h)
    }

    private fun pushSurrounding(snippet: SurroundingSnippet) {
        if (lastSurrounding == snippet) return
        lastSurrounding = snippet
        backend.setImeSurroundingText(snippet.text, snippet.cursorUtf16, snippet.anchorUtf16)
    }

    private fun stopSessionIfCurrent(session: ActiveSession) {
        if (activeSession === session) {
            activeSession = null
            clearCaches()
            backend.setImeEnabled(false, DcompAbi.IME_PURPOSE_NORMAL)
        }
    }

    suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
        val session = ActiveSession.Modern(request)
        activeSession = session
        clearCaches()
        backend.setImeEnabled(true, mapImePurpose(request.imeOptions))

        try {
            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    snapshotFlow {
                        request.focusedRectInRoot() ?: request.textFieldRectInRoot()
                    }.collect { rect ->
                        if (activeSession === session) {
                            pushCursorRect(rect)
                        }
                    }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    snapshotFlow {
                        val st = request.state
                        Triple(st.text, st.selection, st.composition)
                    }.collect { (text, selection, composition) ->
                        if (activeSession !== session) return@collect
                        pushSurrounding(extractSurroundingSnippet(text, selection))
                        if (session.hasActivePreedit && composition == null && !session.inImeEdit) {
                            session.hasActivePreedit = false
                            backend.resetIme()
                        }
                    }
                }
                awaitCancellation()
            }
        } finally {
            stopSessionIfCurrent(session)
        }
    }

    @Suppress("DEPRECATION")
    val legacyTextInputService: PlatformTextInputService = object : PlatformTextInputService {
        override fun startInput(
            value: TextFieldValue,
            imeOptions: ImeOptions,
            onEditCommand: (List<EditCommand>) -> Unit,
            onImeActionPerformed: (ImeAction) -> Unit,
        ) {
            val session = ActiveSession.Legacy(value, onEditCommand)
            activeSession = session
            clearCaches()
            backend.setImeEnabled(true, mapImePurpose(imeOptions))
            pushSurrounding(extractSurroundingSnippet(value.text, value.selection))
        }

        override fun stopInput() {
            val cur = activeSession
            if (cur is ActiveSession.Legacy) {
                stopSessionIfCurrent(cur)
            }
        }

        override fun showSoftwareKeyboard() {}

        override fun hideSoftwareKeyboard() {}

        override fun updateState(oldValue: TextFieldValue?, newValue: TextFieldValue) {
            val cur = activeSession as? ActiveSession.Legacy ?: return
            cur.value = newValue
            pushSurrounding(extractSurroundingSnippet(newValue.text, newValue.selection))
            if (cur.hasActivePreedit && newValue.composition == null && !cur.inImeEdit) {
                cur.hasActivePreedit = false
                backend.resetIme()
            }
        }

        override fun notifyFocusedRect(rect: Rect) {
            if (activeSession is ActiveSession.Legacy) {
                pushCursorRect(rect)
            }
        }

        override fun updateTextLayoutResult(
            textFieldValue: TextFieldValue,
            offsetMapping: OffsetMapping,
            textLayoutResult: TextLayoutResult,
            textFieldToRootTransform: (Matrix) -> Unit,
            innerTextFieldBounds: Rect,
            decorationBoxBounds: Rect,
        ) {
            if (activeSession !is ActiveSession.Legacy) return
            val layoutLen = textLayoutResult.layoutInput.text.length
            val origOffset = textFieldValue.selection.end.coerceIn(0, textFieldValue.text.length)
            val transformed = offsetMapping.originalToTransformed(origOffset).coerceIn(0, layoutLen)
            val localCursor = textLayoutResult.getCursorRect(transformed)
            val matrix = Matrix().also(textFieldToRootTransform)
            val rootCursor = matrix.map(localCursor)
            val targetRect = when {
                rootCursor.isFinite -> rootCursor
                innerTextFieldBounds.isFinite -> innerTextFieldBounds
                decorationBoxBounds.isFinite -> decorationBoxBounds
                else -> null
            }
            pushCursorRect(targetRect)
        }
    }

    fun onNativeImeEvent(eventType: Int, text: String, cursorStart: Int, cursorEnd: Int) {
        val session = activeSession ?: return
        when (session) {
            is ActiveSession.Modern -> handleModernImeEvent(session, eventType, text, cursorStart, cursorEnd)
            is ActiveSession.Legacy -> handleLegacyImeEvent(session, eventType, text, cursorStart, cursorEnd)
        }
        onCompositionDirty()
    }

    private fun handleModernImeEvent(
        session: ActiveSession.Modern,
        eventType: Int,
        text: String,
        cursorStart: Int,
        cursorEnd: Int,
    ) {
        val req = session.request
        session.inImeEdit = true
        try {
            when (eventType) {
                DcompAbi.IME_EVENT_PREEDIT -> {
                    if (text.isEmpty()) {
                        session.hasActivePreedit = false
                        req.editText {
                            setComposingText("", 1)
                            finishComposingText()
                        }
                    } else {
                        val baseStart = req.state.composition?.min ?: req.state.selection.min
                        session.hasActivePreedit = true
                        req.editText {
                            setComposingText(text, 1)
                            if (cursorStart in 0..text.length) {
                                val selStart = baseStart + cursorStart
                                val selEnd = baseStart + (if (cursorEnd in 0..text.length) cursorEnd else cursorStart)
                                if (selStart != baseStart + text.length || selEnd != baseStart + text.length) {
                                    setSelection(selStart, selEnd)
                                }
                            }
                        }
                    }
                }
                DcompAbi.IME_EVENT_COMMIT -> {
                    session.hasActivePreedit = false
                    req.editText {
                        commitText(text, 1)
                    }
                }
                DcompAbi.IME_EVENT_END -> {
                    if (session.hasActivePreedit) {
                        session.hasActivePreedit = false
                        req.editText {
                            setComposingText("", 1)
                            finishComposingText()
                        }
                    }
                }
                DcompAbi.IME_EVENT_DELETE_SURROUND -> {
                    val (beforeCp, afterCp) = utf16SurroundingCountsToCodePoints(
                        req.state.text,
                        req.state.selection,
                        cursorStart,
                        cursorEnd,
                    )
                    if (beforeCp > 0 || afterCp > 0) {
                        req.editText {
                            deleteSurroundingTextInCodePoints(beforeCp, afterCp)
                        }
                    }
                }
            }
        } finally {
            session.inImeEdit = false
        }
    }

    private fun handleLegacyImeEvent(
        session: ActiveSession.Legacy,
        eventType: Int,
        text: String,
        cursorStart: Int,
        cursorEnd: Int,
    ) {
        session.inImeEdit = true
        try {
            when (eventType) {
                DcompAbi.IME_EVENT_PREEDIT -> {
                    if (text.isEmpty()) {
                        session.hasActivePreedit = false
                        session.onEditCommand(
                            listOf(
                                SetComposingTextCommand("", 1),
                                FinishComposingTextCommand(),
                            )
                        )
                    } else {
                        val baseStart = session.value.composition?.min ?: session.value.selection.min
                        session.hasActivePreedit = true
                        val cmds = ArrayList<EditCommand>(2)
                        cmds.add(SetComposingTextCommand(text, 1))
                        if (cursorStart in 0..text.length) {
                            val selStart = baseStart + cursorStart
                            val selEnd = baseStart + (if (cursorEnd in 0..text.length) cursorEnd else cursorStart)
                            if (selStart != baseStart + text.length || selEnd != baseStart + text.length) {
                                cmds.add(SetSelectionCommand(selStart, selEnd))
                            }
                        }
                        session.onEditCommand(cmds)
                    }
                }
                DcompAbi.IME_EVENT_COMMIT -> {
                    session.hasActivePreedit = false
                    session.onEditCommand(listOf(CommitTextCommand(text, 1)))
                }
                DcompAbi.IME_EVENT_END -> {
                    if (session.hasActivePreedit) {
                        session.hasActivePreedit = false
                        session.onEditCommand(
                            listOf(
                                SetComposingTextCommand("", 1),
                                FinishComposingTextCommand(),
                            )
                        )
                    }
                }
                DcompAbi.IME_EVENT_DELETE_SURROUND -> {
                    val before = cursorStart.coerceAtLeast(0)
                    val after = cursorEnd.coerceAtLeast(0)
                    if (before > 0 || after > 0) {
                        session.onEditCommand(listOf(DeleteSurroundingTextCommand(before, after)))
                    }
                }
            }
        } finally {
            session.inImeEdit = false
        }
    }
}
