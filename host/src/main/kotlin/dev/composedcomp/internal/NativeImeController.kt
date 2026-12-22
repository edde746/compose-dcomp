package dev.composedcomp.internal

import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextEditingScope
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.roundToIntRect
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal interface NativeImeBackend {
    /** Whether the platform IME reads surrounding text; when false it is never extracted. */
    val usesSurroundingText: Boolean
    fun setImeState(state: NativeImeStateData)

    /** Cancels the native composition without emitting a commit. */
    fun resetIme(sessionId: Long)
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

private const val SURROUNDING_CONTEXT_CHARS = 512
private const val SURROUNDING_MAX_CHARS = 2048

/**
 * Extracts the text around [selection] with [composition] removed, as `zwp_text_input_v3` requires.
 * Holds at most [SURROUNDING_MAX_CHARS] units (plus surrogate completion); a longer selection keeps
 * the text around its cursor and clamps its anchor to the snippet edge.
 */
internal fun extractSurroundingSnippet(
    text: CharSequence,
    selection: TextRange,
    composition: TextRange?,
): SurroundingSnippet {
    val gapStart = composition?.min ?: 0
    val gapLength = composition?.length ?: 0
    val length = text.length - gapLength

    // Offsets below are in the text without the composition.
    fun withoutGap(offset: Int): Int = when {
        offset <= gapStart -> offset
        offset <= gapStart + gapLength -> gapStart
        else -> offset - gapLength
    }
    fun splitsSurrogatePair(offset: Int): Boolean {
        fun charAt(index: Int) = text[if (index < gapStart) index else index + gapLength]
        return offset in 1..<length && charAt(offset).isLowSurrogate() && charAt(offset - 1).isHighSurrogate()
    }

    val cursor = withoutGap(selection.end)
    val anchor = withoutGap(selection.start)
    var start = (minOf(cursor, anchor) - SURROUNDING_CONTEXT_CHARS).coerceAtLeast(0)
    var end = (maxOf(cursor, anchor) + SURROUNDING_CONTEXT_CHARS).coerceAtMost(length)
    if (end - start > SURROUNDING_MAX_CHARS) {
        start = maxOf(start, cursor - SURROUNDING_MAX_CHARS / 2)
        end = minOf(end, cursor + SURROUNDING_MAX_CHARS / 2)
    }
    if (splitsSurrogatePair(start)) start--
    if (splitsSurrogatePair(end)) end++

    val snippet = buildString(end - start) {
        if (start < gapStart) append(text, start, minOf(end, gapStart))
        if (end > gapStart) append(text, maxOf(start, gapStart) + gapLength, end + gapLength)
    }
    return SurroundingSnippet(snippet, cursor - start, anchor.coerceIn(start, end) - start)
}

/**
 * Connects the focused Compose text field to the native IME (IMM32 or `zwp_text_input_v3`).
 *
 * Every Compose text field, `TextFieldState` or `TextFieldValue` based, arrives through
 * [startInputMethod]. The editor owns the truth: when its composition ends or its caret moves other
 * than through [onNativeImeUpdate], the composition is finished as plain text and the native one
 * cancelled.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal class NativeImeController(
    private val backend: NativeImeBackend,
    private val onCompositionDirty: () -> Unit = {},
) {
    /** [text] is null for password fields, whose text must not be read, not even to detect changes. */
    private data class EditorState(val text: String?, val selection: TextRange, val composition: TextRange?)

    private class Session(val id: Long, val request: PlatformTextInputMethodRequest) {
        val purpose: Int = mapImePurpose(request.imeOptions)

        /** The editor as the last native update left it, while the native IME is composing; else null. */
        var composingState: EditorState? = null

        var lastRect: IntRect? = null
        var lastSurrounding: SurroundingSnippet? = null

        fun readEditor(): EditorState {
            val state = request.state
            return EditorState(
                text = if (purpose == DcompAbi.IME_PURPOSE_PASSWORD) null else state.text,
                selection = state.selection,
                composition = state.composition?.takeUnless { it.collapsed },
            )
        }
    }

    private var lastSessionId: Long = 0L
    private var activeSession: Session? = null

    suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
        val session = Session(++lastSessionId, request)
        try {
            // A restarted session inherits the editor's composition, but the native one died with the
            // previous session: finish it, or the next preedit would overwrite its text.
            if (request.state.composition != null) request.editText { finishComposingText() }
            activeSession = session
            session.lastRect = cursorRect(request)
            session.lastSurrounding = surroundingText(session)
            pushState(session, session.lastRect, session.lastSurrounding)

            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    snapshotFlow { cursorRect(request) }.collect { rect ->
                        if (rect != null && rect != session.lastRect) {
                            session.lastRect = rect
                            pushState(session, rect, surrounding = null)
                        }
                    }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    snapshotFlow { session.readEditor() }.collect {
                        if (!endDivergedComposition(session)) pushSurroundingText(session, fromIme = false)
                    }
                }
                awaitCancellation()
            }
        } finally {
            if (activeSession === session) {
                activeSession = null
                backend.setImeState(
                    NativeImeStateData(enabled = false, sessionId = 0L, purpose = DcompAbi.IME_PURPOSE_NORMAL)
                )
            }
        }
    }

    /** Applies one native update to the active editor as a single edit. */
    fun onNativeImeUpdate(update: NativeImeUpdateData) {
        val session = activeSession ?: return
        if (update.sessionId != session.id) return
        // An update of a composition the user already ended would insert its text a second time.
        if (endDivergedComposition(session)) return

        fun has(flag: Int) = (update.flags and flag) != 0
        val editor = session.request.state
        val edits = ArrayList<TextEditingScope.() -> Unit>()
        // The editor's state as of the edits queued so far; editText exposes no intermediate state.
        var composition = session.composingState?.composition
        var selection = editor.selection
        var length = if (has(DcompAbi.IME_FLAG_DELETE_SURROUND)) editor.length else 0

        if (has(DcompAbi.IME_FLAG_CLEAR_PREEDIT)) {
            composition?.let {
                edits += { commitText("", 1) }
                selection = TextRange(it.min)
                length -= it.length
            }
            composition = null
        }
        if (has(DcompAbi.IME_FLAG_DELETE_SURROUND)) {
            // Not deleteSurroundingTextInCodePoints: for TextFieldValue fields Compose applies its
            // code point counts as UTF-16 units, which would split surrogate pairs.
            val target = selection
            val before = update.deleteBeforeU16.coerceAtMost(target.min)
            val after = update.deleteAfterU16.coerceAtMost(length - target.max)
            if (after > 0) edits += { deleteRange(target.max, target.max + after) }
            if (before > 0) edits += { deleteRange(target.min - before, target.min) }
            selection = TextRange(target.start - before, target.end - before)
            val remaining = selection
            if (before > 0 || after > 0) edits += { setSelection(remaining.start, remaining.end) }
        }
        if (has(DcompAbi.IME_FLAG_COMMIT)) {
            edits += { commitText(update.commitText, 1) }
            selection = TextRange((composition?.min ?: selection.min) + update.commitText.length)
            composition = null
        }
        if (has(DcompAbi.IME_FLAG_PREEDIT)) {
            val start = composition?.min ?: selection.min
            edits += { setComposingText(update.preeditText, 1) }
            composition = TextRange(start, start + update.preeditText.length)
            selection = TextRange(composition.end)
        }
        if (has(DcompAbi.IME_FLAG_PREEDIT_CURSOR) && composition != null && update.preeditCursorStart >= 0) {
            val start = (composition.min + update.preeditCursorStart).coerceAtMost(composition.max)
            val end = if (update.preeditCursorEnd < 0) start else
                (composition.min + update.preeditCursorEnd).coerceAtMost(composition.max)
            if (selection != TextRange(start, end)) edits += { setSelection(start, end) }
        }
        if (edits.isEmpty()) return

        session.request.editText { edits.forEach { it() } }
        if (activeSession !== session) return

        session.composingState = if (composition != null) session.readEditor() else null
        // An InputTransformation that changed the edit has already dropped the composition.
        if (!endDivergedComposition(session, fromIme = true)) pushSurroundingText(session, fromIme = true)
        onCompositionDirty()
    }

    /**
     * Escape while composing discards the preedit on both sides, as native editors do. Returns false when nothing is
     * being composed, and the key goes on to the scene and back navigation.
     */
    fun cancelPreedit(): Boolean {
        val session = activeSession ?: return false
        if (session.composingState == null) return false
        if (!endDivergedComposition(session)) {
            onNativeImeUpdate(
                NativeImeUpdateData(
                    flags = DcompAbi.IME_FLAG_CLEAR_PREEDIT,
                    sessionId = session.id,
                    commitText = "",
                    preeditText = "",
                    deleteBeforeU16 = 0,
                    deleteAfterU16 = 0,
                    preeditCursorStart = -1,
                    preeditCursorEnd = -1,
                )
            )
            backend.resetIme(session.id)
        }
        return true
    }

    private fun TextEditingScope.deleteRange(start: Int, end: Int) {
        setComposingRegion(start, end)
        commitText("", 1)
    }

    /**
     * Ends the composition on both sides if the editor changed since the last native update. The
     * composition range alone does not tell: Compose keeps it when a click moves the caret, and still
     * reports it after dropping it internally because `onValueChange` rewrote the text.
     */
    private fun endDivergedComposition(session: Session, fromIme: Boolean = false): Boolean {
        val expected = session.composingState ?: return false
        val actual = session.readEditor()
        if (actual.composition != null && actual == expected) return false
        session.composingState = null
        if (actual.composition != null) session.request.editText { finishComposingText() }
        pushSurroundingText(session, fromIme)
        backend.resetIme(session.id)
        return true
    }

    /** Null when the platform IME does not use it, and for password fields. */
    private fun surroundingText(session: Session): SurroundingSnippet? {
        if (!backend.usesSurroundingText) return null
        val editor = session.readEditor()
        val text = editor.text ?: return null
        // Outside a native composition, leftover composing text is ordinary text to the IME.
        return extractSurroundingSnippet(text, editor.selection, session.composingState?.composition)
    }

    private fun pushSurroundingText(session: Session, fromIme: Boolean) {
        val snippet = surroundingText(session) ?: return
        if (snippet == session.lastSurrounding) return
        session.lastSurrounding = snippet
        pushState(session, rect = null, snippet, fromIme)
    }

    private fun pushState(
        session: Session,
        rect: IntRect?,
        surrounding: SurroundingSnippet?,
        fromIme: Boolean = false,
    ) {
        backend.setImeState(
            NativeImeStateData(
                enabled = true,
                sessionId = session.id,
                purpose = session.purpose,
                hasCursorRect = rect != null,
                cursorXPx = rect?.left ?: 0,
                cursorYPx = rect?.top ?: 0,
                cursorWPx = rect?.width ?: 0,
                cursorHPx = rect?.height ?: 0,
                hasSurrounding = surrounding != null,
                surroundingText = surrounding?.text ?: "",
                surroundingCursor = surrounding?.cursorUtf16 ?: 0,
                surroundingAnchor = surrounding?.anchorUtf16 ?: 0,
                fromIme = fromIme,
            )
        )
    }

    // TextFieldValue fields report Rect.Zero until their first layout.
    private fun cursorRect(request: PlatformTextInputMethodRequest): IntRect? =
        (request.focusedRectInRoot() ?: request.textFieldRectInRoot())
            ?.takeIf { it.isFinite && it != Rect.Zero }
            ?.roundToIntRect()
}
