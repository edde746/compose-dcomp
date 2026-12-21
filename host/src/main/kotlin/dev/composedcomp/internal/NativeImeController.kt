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
import androidx.compose.ui.text.input.TextEditingScope
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal interface NativeImeBackend {
    fun setImeState(state: NativeImeStateData)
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

private fun mapCollapsedOffset(pos: Int, compMin: Int, compMax: Int): Int = when {
    pos <= compMin -> pos
    pos <= compMax -> compMin
    else -> pos - (compMax - compMin)
}

/**
 * Extracts a bounded UTF-16 surrounding-text snippet centered around [selection] with any active
 * [composition] collapsed to the cursor (matching `zwp_text_input_v3` surrounding-text semantics)
 * and without splitting UTF-16 surrogate pairs at window boundaries.
 */
internal fun extractSurroundingSnippet(
    fullText: CharSequence,
    selection: TextRange,
    composition: TextRange? = null,
    maxHalfChars: Int = 512,
): SurroundingSnippet {
    val effectiveText: CharSequence
    val effectiveSelection: TextRange
    if (composition != null && !composition.collapsed) {
        val rawLen = fullText.length
        val cMin = composition.min.coerceIn(0, rawLen)
        val cMax = composition.max.coerceIn(cMin, rawLen)
        val sb = StringBuilder(rawLen - (cMax - cMin))
        sb.append(fullText, 0, cMin)
        sb.append(fullText, cMax, rawLen)
        effectiveText = sb
        val mappedStart = mapCollapsedOffset(selection.start.coerceIn(0, rawLen), cMin, cMax)
        val mappedEnd = mapCollapsedOffset(selection.end.coerceIn(0, rawLen), cMin, cMax)
        effectiveSelection = TextRange(mappedStart, mappedEnd)
    } else {
        effectiveText = fullText
        effectiveSelection = selection
    }

    val len = effectiveText.length
    if (len == 0) return SurroundingSnippet("", 0, 0)
    val selStart = effectiveSelection.start.coerceIn(0, len)
    val selEnd = effectiveSelection.end.coerceIn(0, len)
    val selMin = minOf(selStart, selEnd)
    val selMax = maxOf(selStart, selEnd)

    var winStart = (selMin - maxHalfChars).coerceAtLeast(0)
    var winEnd = (selMax + maxHalfChars).coerceAtMost(len)
    // Never split a UTF-16 surrogate pair at either window edge
    if (winStart > 0 && winStart < len && Character.isLowSurrogate(effectiveText[winStart]) &&
        Character.isHighSurrogate(effectiveText[winStart - 1])
    ) {
        winStart--
    }
    if (winEnd > winStart && winEnd < len && Character.isLowSurrogate(effectiveText[winEnd]) &&
        Character.isHighSurrogate(effectiveText[winEnd - 1])
    ) {
        winEnd++
    }
    val snippet = effectiveText.subSequence(winStart, winEnd).toString()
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
 * Bridges native OS IME updates (Windows IMM32 / Linux Wayland `zwp_text_input_v3`) to both
 * modern Compose `BasicTextField(TextFieldState)` ([startInputMethod]) and legacy
 * `BasicTextField(TextFieldValue)` / Material `TextField` ([legacyTextInputService]),
 * with zero AWT dependencies, strict per-editor session isolation, and password-field protection.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal class NativeImeController(
    private val backend: NativeImeBackend,
    private val onCompositionDirty: () -> Unit = {},
) {
    private sealed interface EditStep {
        data object ClearPreedit : EditStep
        data class DeleteSurrounding(val beforeU16: Int, val afterU16: Int, val beforeCp: Int, val afterCp: Int) : EditStep
        data class Commit(val text: String) : EditStep
        data class SetPreedit(val text: String) : EditStep
        data class SetSelection(val start: Int, val end: Int) : EditStep
    }

    private data class EditorSnapshot(
        val text: CharSequence,
        val selection: TextRange,
        val composition: TextRange?,
    )

    private sealed interface ActiveSession {
        val sessionId: Long
        val purpose: Int
        val isSecure: Boolean
        var hasActivePreedit: Boolean
        var inImeEdit: Boolean

        fun readNonSecureSnapshot(): EditorSnapshot?
        fun readCompositionRange(): TextRange?
        fun applyBatch(steps: List<EditStep>)

        class Modern(
            override val sessionId: Long,
            override val purpose: Int,
            override val isSecure: Boolean,
            val request: PlatformTextInputMethodRequest,
        ) : ActiveSession {
            override var hasActivePreedit: Boolean = false
            override var inImeEdit: Boolean = false

            override fun readNonSecureSnapshot(): EditorSnapshot? {
                if (isSecure) return null
                val st = request.state
                return EditorSnapshot(st.text, st.selection, st.composition)
            }

            override fun readCompositionRange(): TextRange? = request.state.composition

            override fun applyBatch(steps: List<EditStep>) {
                if (steps.isEmpty()) return
                request.editText {
                    applyStepsToModernScope(steps)
                }
            }

            private fun TextEditingScope.applyStepsToModernScope(steps: List<EditStep>) {
                for (step in steps) {
                    when (step) {
                        EditStep.ClearPreedit -> {
                            setComposingText("", 1)
                            finishComposingText()
                        }
                        is EditStep.DeleteSurrounding -> {
                            if (step.beforeCp > 0 || step.afterCp > 0) {
                                deleteSurroundingTextInCodePoints(step.beforeCp, step.afterCp)
                            }
                        }
                        is EditStep.Commit -> commitText(step.text, 1)
                        is EditStep.SetPreedit -> setComposingText(step.text, 1)
                        is EditStep.SetSelection -> setSelection(step.start, step.end)
                    }
                }
            }
        }

        class Legacy(
            override val sessionId: Long,
            override val purpose: Int,
            override val isSecure: Boolean,
            var value: TextFieldValue?,
            var secureCompositionRange: TextRange?,
            val onEditCommand: (List<EditCommand>) -> Unit,
        ) : ActiveSession {
            override var hasActivePreedit: Boolean = false
            override var inImeEdit: Boolean = false
            var updatedDuringImeEdit: Boolean = false

            override fun readNonSecureSnapshot(): EditorSnapshot? {
                if (isSecure) return null
                val v = value ?: return null
                return EditorSnapshot(v.text, v.selection, v.composition)
            }

            override fun readCompositionRange(): TextRange? =
                if (isSecure) secureCompositionRange else value?.composition

            override fun applyBatch(steps: List<EditStep>) {
                if (steps.isEmpty()) return
                val cmds = ArrayList<EditCommand>(steps.size + 1)
                for (step in steps) {
                    when (step) {
                        EditStep.ClearPreedit -> {
                            cmds.add(SetComposingTextCommand("", 1))
                            cmds.add(FinishComposingTextCommand())
                        }
                        is EditStep.DeleteSurrounding -> {
                            if (step.beforeU16 > 0 || step.afterU16 > 0) {
                                cmds.add(DeleteSurroundingTextCommand(step.beforeU16, step.afterU16))
                            }
                        }
                        is EditStep.Commit -> cmds.add(CommitTextCommand(step.text, 1))
                        is EditStep.SetPreedit -> cmds.add(SetComposingTextCommand(step.text, 1))
                        is EditStep.SetSelection -> cmds.add(SetSelectionCommand(step.start, step.end))
                    }
                }
                if (cmds.isNotEmpty()) {
                    onEditCommand(cmds)
                }
            }
        }
    }

    private var nextSessionId: Long = 0L
    private var activeSession: ActiveSession? = null
    private var lastRect: IntArray? = null
    private var lastSurrounding: SurroundingSnippet? = null

    val isSessionActive: Boolean
        get() = activeSession != null

    val currentSessionId: Long
        get() = activeSession?.sessionId ?: 0L

    private fun clearCaches() {
        lastRect = null
        lastSurrounding = null
    }

    private fun sanitizeRect(rect: Rect?): IntArray? {
        if (rect == null || !rect.isFinite) return null
        return intArrayOf(
            rect.left.roundToInt(),
            rect.top.roundToInt(),
            rect.width.roundToInt().coerceAtLeast(1),
            rect.height.roundToInt().coerceAtLeast(1),
        )
    }

    private fun pushInitialState(session: ActiveSession, initialRect: IntArray?, initialSurrounding: SurroundingSnippet?) {
        clearCaches()
        lastRect = initialRect
        val exportSurrounding = if (session.isSecure) null else initialSurrounding
        lastSurrounding = exportSurrounding
        backend.setImeState(
            NativeImeStateData(
                enabled = true,
                sessionId = session.sessionId,
                purpose = session.purpose,
                hasCursorRect = initialRect != null,
                cursorXPx = initialRect?.get(0) ?: 0,
                cursorYPx = initialRect?.get(1) ?: 0,
                cursorWPx = initialRect?.get(2) ?: 1,
                cursorHPx = initialRect?.get(3) ?: 1,
                hasSurrounding = exportSurrounding != null,
                surroundingText = exportSurrounding?.text ?: "",
                surroundingCursor = exportSurrounding?.cursorUtf16 ?: 0,
                surroundingAnchor = exportSurrounding?.anchorUtf16 ?: 0,
                fromIme = false,
            )
        )
    }

    private fun pushCursorRect(session: ActiveSession, rect: Rect?) {
        val next = sanitizeRect(rect) ?: return
        val prev = lastRect
        if (prev != null && prev[0] == next[0] && prev[1] == next[1] && prev[2] == next[2] && prev[3] == next[3]) {
            return
        }
        lastRect = next
        backend.setImeState(
            NativeImeStateData(
                enabled = true,
                sessionId = session.sessionId,
                purpose = session.purpose,
                hasCursorRect = true,
                cursorXPx = next[0],
                cursorYPx = next[1],
                cursorWPx = next[2],
                cursorHPx = next[3],
                hasSurrounding = false,
                fromIme = false,
            )
        )
    }

    private fun pushSurrounding(session: ActiveSession, snippet: SurroundingSnippet, fromIme: Boolean) {
        if (session.isSecure) return
        if (lastSurrounding == snippet) return
        lastSurrounding = snippet
        backend.setImeState(
            NativeImeStateData(
                enabled = true,
                sessionId = session.sessionId,
                purpose = session.purpose,
                hasCursorRect = false,
                hasSurrounding = true,
                surroundingText = snippet.text,
                surroundingCursor = snippet.cursorUtf16,
                surroundingAnchor = snippet.anchorUtf16,
                fromIme = fromIme,
            )
        )
    }

    private fun stopSessionIfCurrent(session: ActiveSession) {
        if (activeSession === session) {
            activeSession = null
            clearCaches()
            backend.setImeState(
                NativeImeStateData(
                    enabled = false,
                    sessionId = 0L,
                    purpose = DcompAbi.IME_PURPOSE_NORMAL,
                )
            )
        }
    }

    suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
        val purpose = mapImePurpose(request.imeOptions)
        val isSecure = (purpose == DcompAbi.IME_PURPOSE_PASSWORD)
        val sessionId = ++nextSessionId
        val session = ActiveSession.Modern(sessionId, purpose, isSecure, request)
        session.hasActivePreedit = request.state.composition?.let { !it.collapsed } ?: false
        activeSession = session

        val initialRect = sanitizeRect(request.focusedRectInRoot() ?: request.textFieldRectInRoot())
        val initialSurrounding = if (!isSecure) {
            val st = request.state
            extractSurroundingSnippet(st.text, st.selection, st.composition)
        } else {
            null
        }
        pushInitialState(session, initialRect, initialSurrounding)

        try {
            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    snapshotFlow {
                        request.focusedRectInRoot() ?: request.textFieldRectInRoot()
                    }.collect { rect ->
                        if (activeSession === session) {
                            pushCursorRect(session, rect)
                        }
                    }
                }
                if (!isSecure) {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        snapshotFlow {
                            val st = request.state
                            Triple(st.text, st.selection, st.composition)
                        }.collect { (text, selection, composition) ->
                            if (activeSession !== session) return@collect
                            if (session.inImeEdit) return@collect
                            pushSurrounding(
                                session,
                                extractSurroundingSnippet(text, selection, composition),
                                fromIme = false,
                            )
                            val composing = composition != null && !composition.collapsed
                            if (session.hasActivePreedit && !composing) {
                                session.hasActivePreedit = false
                                backend.resetIme(session.sessionId)
                            } else {
                                session.hasActivePreedit = composing
                            }
                        }
                    }
                } else {
                    // Track ONLY the non-secret composition range for secure fields (never reading text
                    // or selection) so external composition termination resets OS IME and clears stale state.
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        snapshotFlow { request.state.composition }.collect { composition ->
                            if (activeSession !== session) return@collect
                            if (session.inImeEdit) return@collect
                            val composing = composition != null && !composition.collapsed
                            if (session.hasActivePreedit && !composing) {
                                session.hasActivePreedit = false
                                backend.resetIme(session.sessionId)
                            } else {
                                session.hasActivePreedit = composing
                            }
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
            val purpose = mapImePurpose(imeOptions)
            val isSecure = (purpose == DcompAbi.IME_PURPOSE_PASSWORD)
            val sessionId = ++nextSessionId
            // Never cache plaintext of secure fields on the session object; track only composition range.
            val session = ActiveSession.Legacy(
                sessionId = sessionId,
                purpose = purpose,
                isSecure = isSecure,
                value = if (isSecure) null else value,
                secureCompositionRange = if (isSecure) value.composition else null,
                onEditCommand = onEditCommand,
            )
            session.hasActivePreedit = value.composition?.let { !it.collapsed } ?: false
            activeSession = session
            val initialSurrounding = if (!isSecure) {
                extractSurroundingSnippet(value.text, value.selection, value.composition)
            } else {
                null
            }
            pushInitialState(session, initialRect = null, initialSurrounding = initialSurrounding)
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
            if (cur.isSecure) {
                cur.secureCompositionRange = newValue.composition
                if (cur.inImeEdit) {
                    cur.updatedDuringImeEdit = true
                    return
                }
                val composing = newValue.composition?.let { !it.collapsed } ?: false
                if (cur.hasActivePreedit && !composing) {
                    cur.hasActivePreedit = false
                    backend.resetIme(cur.sessionId)
                } else {
                    cur.hasActivePreedit = composing
                }
                return
            }
            cur.value = newValue
            if (cur.inImeEdit) {
                cur.updatedDuringImeEdit = true
                return
            }
            pushSurrounding(
                cur,
                extractSurroundingSnippet(newValue.text, newValue.selection, newValue.composition),
                fromIme = false,
            )
            val composing = newValue.composition?.let { !it.collapsed } ?: false
            if (cur.hasActivePreedit && !composing) {
                cur.hasActivePreedit = false
                backend.resetIme(cur.sessionId)
            } else {
                cur.hasActivePreedit = composing
            }
        }

        override fun notifyFocusedRect(rect: Rect) {
            val cur = activeSession as? ActiveSession.Legacy ?: return
            pushCursorRect(cur, rect)
        }

        override fun updateTextLayoutResult(
            textFieldValue: TextFieldValue,
            offsetMapping: OffsetMapping,
            textLayoutResult: TextLayoutResult,
            textFieldToRootTransform: (Matrix) -> Unit,
            innerTextFieldBounds: Rect,
            decorationBoxBounds: Rect,
        ) {
            val cur = activeSession as? ActiveSession.Legacy ?: return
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
            pushCursorRect(cur, targetRect)
        }
    }

    /**
     * Escape during an active preedit cancels the composition (and the OS IME's), as native editors do,
     * instead of reaching the scene or back navigation. False when nothing is being composed.
     */
    fun cancelPreedit(): Boolean {
        val session = activeSession ?: return false
        if (!session.hasActivePreedit) return false
        onNativeImeUpdate(
            NativeImeUpdateData(
                flags = DcompAbi.IME_FLAG_CLEAR_PREEDIT,
                sessionId = session.sessionId,
                commitText = "",
                preeditText = "",
                deleteBeforeU16 = 0,
                deleteAfterU16 = 0,
                preeditCursorStart = -1,
                preeditCursorEnd = -1,
            )
        )
        session.hasActivePreedit = false
        backend.resetIme(session.sessionId)
        return true
    }

    /**
     * Applies one atomic native IME batch (`clear -> delete -> commit -> new preedit / cursor move`)
     * for the active editor session, rejecting batches stamped with any stale session ID, and
     * publishes the resulting collapsed surrounding text once with `fromIme = true`.
     */
    fun onNativeImeUpdate(update: NativeImeUpdateData) {
        val session = activeSession ?: return
        if (update.sessionId != session.sessionId) return
        if (update.flags == 0) return

        val steps = ArrayList<EditStep>(5)
        var simText: StringBuilder? = null
        var simSel = TextRange.Zero
        var simComp: TextRange? = null

        if (!session.isSecure) {
            val snap = session.readNonSecureSnapshot()
            if (snap != null) {
                simText = StringBuilder(snap.text)
                simSel = snap.selection
                simComp = snap.composition
            }
        } else {
            // Read only real composition range metadata (never plaintext or selection) so cancel never
            // acts on a stale boolean and can never delete an ordinary password selection.
            simComp = session.readCompositionRange()
        }

        val hasClear = (update.flags and DcompAbi.IME_FLAG_CLEAR_PREEDIT) != 0
        val hasDelete = (update.flags and DcompAbi.IME_FLAG_DELETE_SURROUND) != 0 &&
            (update.deleteBeforeU16 > 0 || update.deleteAfterU16 > 0)
        val hasCommit = (update.flags and DcompAbi.IME_FLAG_COMMIT) != 0
        val hasPreedit = (update.flags and DcompAbi.IME_FLAG_PREEDIT) != 0
        val hasPreeditCursor = (update.flags and DcompAbi.IME_FLAG_PREEDIT_CURSOR) != 0

        fun emitClearIfComposing() {
            val activeComp = simComp?.takeUnless { it.collapsed } ?: return
            steps.add(EditStep.ClearPreedit)
            val sb = simText
            if (sb != null) {
                val cMin = activeComp.min.coerceIn(0, sb.length)
                val cMax = activeComp.max.coerceIn(cMin, sb.length)
                sb.delete(cMin, cMax)
                simSel = TextRange(cMin, cMin)
            }
            simComp = null
            session.hasActivePreedit = false
        }

        // 1. Replace existing preedit with cursor (only when a composition is actually active)
        if (hasClear) {
            emitClearIfComposing()
        }

        // 2. Delete requested surrounding text around [selection.min, selection.max] (non-secure only)
        if (hasDelete && !session.isSecure) {
            if (simComp?.collapsed == false) {
                emitClearIfComposing()
            }
            val sb = simText
            if (sb != null) {
                val sMin = simSel.min.coerceIn(0, sb.length)
                val sMax = simSel.max.coerceIn(sMin, sb.length)
                val beforeU16 = update.deleteBeforeU16.coerceAtMost(sMin)
                val afterU16 = update.deleteAfterU16.coerceAtMost(sb.length - sMax)
                if (beforeU16 > 0 || afterU16 > 0) {
                    val (beforeCp, afterCp) = utf16SurroundingCountsToCodePoints(sb, simSel, beforeU16, afterU16)
                    steps.add(EditStep.DeleteSurrounding(beforeU16, afterU16, beforeCp, afterCp))
                    val afterEnd = (sMax + afterU16).coerceAtMost(sb.length)
                    if (afterEnd > sMax) sb.delete(sMax, afterEnd)
                    val beforeStart = (sMin - beforeU16).coerceAtLeast(0)
                    if (sMin > beforeStart) {
                        val removed = sMin - beforeStart
                        sb.delete(beforeStart, sMin)
                        simSel = TextRange(
                            (simSel.start - removed).coerceIn(0, sb.length),
                            (simSel.end - removed).coerceIn(0, sb.length),
                        )
                    }
                    simComp = null
                }
            }
        }

        // 3. Insert commit string (ignore empty commit when not composing so normal selections stay intact)
        if (hasCommit) {
            val composingNow = (simComp?.collapsed == false)
            if (update.commitText.isNotEmpty() || composingNow) {
                steps.add(EditStep.Commit(update.commitText))
                val sb = simText
                if (sb != null) {
                    val start = (simComp?.min ?: simSel.min).coerceIn(0, sb.length)
                    val end = (simComp?.max ?: simSel.max).coerceIn(start, sb.length)
                    sb.replace(start, end, update.commitText)
                    val caret = start + update.commitText.length
                    simSel = TextRange(caret, caret)
                }
                simComp = null
                session.hasActivePreedit = false
            }
        }

        // 4a. Insert new preedit text (or clear active composition if preedit is empty; never touch normal selection)
        if (hasPreedit) {
            if (update.preeditText.isEmpty()) {
                emitClearIfComposing()
            } else {
                val baseStart = simText?.let { sb -> (simComp?.min ?: simSel.min).coerceIn(0, sb.length) }
                steps.add(EditStep.SetPreedit(update.preeditText))
                val sb = simText
                if (sb != null && baseStart != null) {
                    val end = (simComp?.max ?: simSel.max).coerceIn(baseStart, sb.length)
                    sb.replace(baseStart, end, update.preeditText)
                    simComp = TextRange(baseStart, baseStart + update.preeditText.length)
                    val defaultCaret = baseStart + update.preeditText.length
                    simSel = TextRange(defaultCaret, defaultCaret)
                    if (hasPreeditCursor && update.preeditCursorStart in 0..update.preeditText.length) {
                        val selStart = baseStart + update.preeditCursorStart
                        val selEnd = baseStart + (
                            if (update.preeditCursorEnd in 0..update.preeditText.length) {
                                update.preeditCursorEnd
                            } else {
                                update.preeditCursorStart
                            }
                        )
                        if (selStart != defaultCaret || selEnd != defaultCaret) {
                            steps.add(EditStep.SetSelection(selStart, selEnd))
                            simSel = TextRange(selStart, selEnd)
                        }
                    }
                } else {
                    simComp = TextRange(0, update.preeditText.length)
                }
                session.hasActivePreedit = true
            }
        } else if (hasPreeditCursor && !session.isSecure) {
            // 4b. Cursor-only update (e.g. Windows GCS_CURSORPOS without GCS_COMPSTR): move inline caret
            // inside the active composition without replacing the composing string.
            val activeComp = simComp?.takeUnless { it.collapsed }
            if (activeComp != null && update.preeditCursorStart >= 0) {
                val compLen = activeComp.length
                val relStart = update.preeditCursorStart.coerceIn(0, compLen)
                val relEnd = (if (update.preeditCursorEnd >= 0) update.preeditCursorEnd else relStart).coerceIn(0, compLen)
                val selStart = activeComp.min + relStart
                val selEnd = activeComp.min + relEnd
                if (selStart != simSel.start || selEnd != simSel.end) {
                    steps.add(EditStep.SetSelection(selStart, selEnd))
                    simSel = TextRange(selStart, selEnd)
                }
            }
        }

        if (steps.isEmpty()) {
            session.hasActivePreedit = (simComp?.collapsed == false)
            return
        }

        session.inImeEdit = true
        if (session is ActiveSession.Legacy) {
            session.updatedDuringImeEdit = false
        }
        try {
            session.applyBatch(steps)
        } finally {
            session.inImeEdit = false
        }

        // 5. Reconcile post-edit composition range (all fields) and publish collapsed surrounding
        //    text once with fromIme = true (non-secure fields only).
        if (activeSession === session) {
            if (session.isSecure) {
                when (session) {
                    is ActiveSession.Modern -> {
                        val postComp = session.request.state.composition
                        session.hasActivePreedit = postComp?.let { !it.collapsed } ?: false
                    }
                    is ActiveSession.Legacy -> {
                        if (session.updatedDuringImeEdit) {
                            session.hasActivePreedit = session.secureCompositionRange?.let { !it.collapsed } ?: false
                        } else {
                            session.secureCompositionRange = simComp
                            session.hasActivePreedit = simComp?.let { !it.collapsed } ?: false
                        }
                    }
                }
            } else {
                val postSnippet = when (session) {
                    is ActiveSession.Modern -> {
                        val st = session.request.state
                        session.hasActivePreedit = st.composition?.let { !it.collapsed } ?: false
                        extractSurroundingSnippet(st.text, st.selection, st.composition)
                    }
                    is ActiveSession.Legacy -> {
                        val updatedVal = if (session.updatedDuringImeEdit) session.value else null
                        if (updatedVal != null) {
                            session.hasActivePreedit = updatedVal.composition?.let { !it.collapsed } ?: false
                            extractSurroundingSnippet(updatedVal.text, updatedVal.selection, updatedVal.composition)
                        } else {
                            val sb = simText
                            if (sb != null) {
                                val predictedText = sb.toString()
                                session.value = TextFieldValue(predictedText, simSel, simComp)
                                extractSurroundingSnippet(predictedText, simSel, simComp)
                            } else {
                                null
                            }
                        }
                    }
                }
                if (postSnippet != null) {
                    pushSurrounding(session, postSnippet, fromIme = true)
                }
            }
        }

        onCompositionDirty()
    }
}
