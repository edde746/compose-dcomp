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

    private class FakeImeBackend(
        private val onResetHook: ((Long) -> Unit)? = null,
    ) : NativeImeBackend {
        val stateCalls = mutableListOf<NativeImeStateData>()
        val resetSessionIds = mutableListOf<Long>()

        override fun setImeState(state: NativeImeStateData) {
            stateCalls.add(state)
        }

        override fun resetIme(sessionId: Long) {
            resetSessionIds.add(sessionId)
            onResetHook?.invoke(sessionId)
        }
    }

    /** In-memory Compose TextField2 model matching Compose's TextFieldBuffer semantics. */
    private class FakeModernField(
        initialText: String = "",
        initialSelection: TextRange = TextRange(initialText.length),
        override val imeOptions: ImeOptions = ImeOptions.Default,
        initialRect: Rect = Rect(120f, 80f, 122f, 104f),
        private val forbidTextRead: Boolean = false,
    ) : PlatformTextInputMethodRequest {
        private var textState by mutableStateOf(initialText)
        private var selectionState by mutableStateOf(initialSelection)
        private var compositionState by mutableStateOf<TextRange?>(null)
        var focusedRect by mutableStateOf(initialRect)

        var textReadCount = 0
        var editBatchCount = 0
        var setComposingTextCallCount = 0

        val text: String get() = textState
        val selection: TextRange get() = selectionState
        val composition: TextRange? get() = compositionState

        fun clearCompositionExternally(moveCaretTo: Int? = null) {
            compositionState = null
            if (moveCaretTo != null) {
                selectionState = TextRange(moveCaretTo, moveCaretTo)
            }
            Snapshot.sendApplyNotifications()
        }

        fun setSelectionExternally(range: TextRange) {
            selectionState = range
            Snapshot.sendApplyNotifications()
        }

        private val editorStateImpl = object : TextEditorState {
            override val selection: TextRange get() = selectionState
            override val composition: TextRange? get() = compositionState
            override val text: String
                get() {
                    textReadCount++
                    if (forbidTextRead) error("Secure password field plaintext must never be read by IME controller")
                    return textState
                }
            override val length: Int
                get() {
                    textReadCount++
                    if (forbidTextRead) error("Secure password field length must never be read by IME controller")
                    return textState.length
                }
            override fun get(index: Int): Char {
                textReadCount++
                if (forbidTextRead) error("Secure password field char must never be read by IME controller")
                return textState[index]
            }
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
                textReadCount++
                if (forbidTextRead) error("Secure password field subSequence must never be read by IME controller")
                return textState.subSequence(startIndex, endIndex)
            }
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
            editBatchCount++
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
                        selStart = (selStart - removed).coerceIn(0, sb.length)
                        selEnd = (selEnd - removed).coerceIn(0, sb.length)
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
                    setComposingTextCallCount++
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

    private fun preeditUpdate(
        sid: Long,
        text: String,
        cStart: Int = text.length,
        cEnd: Int = cStart,
    ) = NativeImeUpdateData(
        flags = DcompAbi.IME_FLAG_PREEDIT or (if (cStart >= 0) DcompAbi.IME_FLAG_PREEDIT_CURSOR else 0),
        sessionId = sid,
        commitText = "",
        preeditText = text,
        deleteBeforeU16 = 0,
        deleteAfterU16 = 0,
        preeditCursorStart = cStart,
        preeditCursorEnd = cEnd,
    )

    private fun commitUpdate(sid: Long, text: String) = NativeImeUpdateData(
        flags = DcompAbi.IME_FLAG_COMMIT,
        sessionId = sid,
        commitText = text,
        preeditText = "",
        deleteBeforeU16 = 0,
        deleteAfterU16 = 0,
        preeditCursorStart = -1,
        preeditCursorEnd = -1,
    )

    private fun clearUpdate(sid: Long) = NativeImeUpdateData(
        flags = DcompAbi.IME_FLAG_CLEAR_PREEDIT,
        sessionId = sid,
        commitText = "",
        preeditText = "",
        deleteBeforeU16 = 0,
        deleteAfterU16 = 0,
        preeditCursorStart = -1,
        preeditCursorEnd = -1,
    )

    @Test
    fun `modern TextField2 handles atomic multi-event CJK composition commit cancel and cursor-only update`() = runBlocking {
        val backend = FakeImeBackend()
        var dirtyCount = 0
        val controller = NativeImeController(backend, onCompositionDirty = { dirtyCount++ })
        val field = FakeModernField(initialText = "a漢b", initialSelection = TextRange(2, 2))

        val job = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(field) }
        try {
            yield()
            assertTrue(controller.isSessionActive)
            val sid = controller.currentSessionId
            assertTrue(sid > 0L)
            // Initial enable sends complete initial state (rect + surrounding) in ONE call
            assertEquals(1, backend.stateCalls.size)
            val init = backend.stateCalls[0]
            assertTrue(init.enabled && init.hasCursorRect && init.hasSurrounding && !init.fromIme)
            assertEquals("a漢b", init.surroundingText)
            assertEquals(2, init.surroundingCursor)
            assertEquals(2, init.surroundingAnchor)

            // 1. Preedit "か" inserted at caret 2 -> text "a漢かb", but collapsed surrounding stays "a漢b"@2:2 (no spam!)
            val callsBeforePreedit = backend.stateCalls.size
            controller.onNativeImeUpdate(preeditUpdate(sid, "か", 1, 1))
            assertEquals("a漢かb", field.text)
            assertEquals(TextRange(2, 3), field.composition)
            assertEquals(callsBeforePreedit, backend.stateCalls.size)

            // 2. Atomic multi-event batch: CLEAR_PREEDIT + DELETE_SURROUND(before=1:'漢') + COMMIT("字") + PREEDIT("ねご", cur=1)
            val batchesBefore = field.editBatchCount
            controller.onNativeImeUpdate(
                NativeImeUpdateData(
                    flags = DcompAbi.IME_FLAG_CLEAR_PREEDIT or
                        DcompAbi.IME_FLAG_DELETE_SURROUND or
                        DcompAbi.IME_FLAG_COMMIT or
                        DcompAbi.IME_FLAG_PREEDIT or
                        DcompAbi.IME_FLAG_PREEDIT_CURSOR,
                    sessionId = sid,
                    commitText = "字",
                    preeditText = "ねご",
                    deleteBeforeU16 = 1,
                    deleteAfterU16 = 0,
                    preeditCursorStart = 1,
                    preeditCursorEnd = 1,
                )
            )
            // Must apply in ONE single atomic editText call, then publish ONCE with fromIme = true and collapsed preedit
            assertEquals(batchesBefore + 1, field.editBatchCount)
            assertEquals("a字ねごb", field.text)
            assertEquals(TextRange(2, 4), field.composition)
            assertEquals(TextRange(3, 3), field.selection)
            val published = backend.stateCalls.last()
            assertTrue(published.hasSurrounding && published.fromIme)
            assertEquals("a字b", published.surroundingText)
            assertEquals(2, published.surroundingCursor)
            assertEquals(2, published.surroundingAnchor)
            // Snapshot collector firing asynchronously must NOT emit a duplicate OTHER publish!
            val countAfterBatch = backend.stateCalls.size
            yield()
            assertEquals(countAfterBatch, backend.stateCalls.size)

            // 3. Cursor-only GCS_CURSORPOS update moves inline caret inside "ねご" WITHOUT calling setComposingText
            val setCompBefore = field.setComposingTextCallCount
            controller.onNativeImeUpdate(
                NativeImeUpdateData(
                    flags = DcompAbi.IME_FLAG_PREEDIT_CURSOR,
                    sessionId = sid,
                    commitText = "",
                    preeditText = "",
                    deleteBeforeU16 = 0,
                    deleteAfterU16 = 0,
                    preeditCursorStart = 0,
                    preeditCursorEnd = 0,
                )
            )
            assertEquals(setCompBefore, field.setComposingTextCallCount)
            assertEquals("a字ねごb", field.text)
            assertEquals(TextRange(2, 4), field.composition)
            assertEquals(TextRange(2, 2), field.selection)

            // 4. Cancel composition -> removes "ねご", leaves "a字b", composition=null
            controller.onNativeImeUpdate(clearUpdate(sid))
            assertEquals("a字b", field.text)
            assertNull(field.composition)
            assertEquals(TextRange(2, 2), field.selection)

            // 5. Spurious empty preedit & CLEAR_PREEDIT when NOT composing must NOT delete a normal selection!
            field.setSelectionExternally(TextRange(1, 2)) // select "字"
            yield()
            controller.onNativeImeUpdate(preeditUpdate(sid, "", -1, -1))
            controller.onNativeImeUpdate(clearUpdate(sid))
            assertEquals("a字b", field.text)
            assertEquals(TextRange(1, 2), field.selection)

            // 6. a[字]b with selection [1, 2]: DELETE_SURROUND(before=1:'a') + COMMIT("新") -> "新b"
            controller.onNativeImeUpdate(
                NativeImeUpdateData(
                    flags = DcompAbi.IME_FLAG_DELETE_SURROUND or DcompAbi.IME_FLAG_COMMIT,
                    sessionId = sid,
                    commitText = "新",
                    preeditText = "",
                    deleteBeforeU16 = 1,
                    deleteAfterU16 = 0,
                    preeditCursorStart = -1,
                    preeditCursorEnd = -1,
                )
            )
            assertEquals("新b", field.text)
            assertEquals(TextRange(1, 1), field.selection)

            // 7. Supplementary CJK Ext B surrogate pair + DELETE_SURROUND(2 UTF-16 units = 1 code point)
            val extB = "\uD840\uDC00"
            controller.onNativeImeUpdate(commitUpdate(sid, extB))
            assertEquals("新${extB}b", field.text)
            controller.onNativeImeUpdate(
                NativeImeUpdateData(
                    flags = DcompAbi.IME_FLAG_DELETE_SURROUND,
                    sessionId = sid,
                    commitText = "",
                    preeditText = "",
                    deleteBeforeU16 = 2,
                    deleteAfterU16 = 0,
                    preeditCursorStart = -1,
                    preeditCursorEnd = -1,
                )
            )
            assertEquals("新b", field.text)
            assertTrue(dirtyCount > 0)
        } finally {
            job.cancelAndJoin()
        }

        assertFalse(controller.isSessionActive)
        assertFalse(backend.stateCalls.last().enabled)
    }

    @Test
    fun `password fields never read cache or export plaintext and cleanly transition to ordinary fields`() = runBlocking {
        val backend = FakeImeBackend()
        val controller = NativeImeController(backend)

        // Password field with strict read-tripwire
        val pwField = FakeModernField(
            initialText = "TopSecretPassword!42",
            imeOptions = ImeOptions(keyboardType = KeyboardType.Password),
            forbidTextRead = true,
        )
        val pwJob = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(pwField) }
        try {
            yield()
            assertEquals(0, pwField.textReadCount)
            assertEquals(1, backend.stateCalls.size)
            assertEquals(DcompAbi.IME_PURPOSE_PASSWORD, backend.stateCalls[0].purpose)
            assertFalse(backend.stateCalls[0].hasSurrounding)
            assertEquals("", backend.stateCalls[0].surroundingText)
        } finally {
            pwJob.cancelAndJoin()
        }
        assertEquals(0, pwField.textReadCount)

        // NumberPassword field with strict read-tripwire
        val pinField = FakeModernField(
            initialText = "847291",
            imeOptions = ImeOptions(keyboardType = KeyboardType.NumberPassword),
            forbidTextRead = true,
        )
        val pinJob = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(pinField) }
        try {
            yield()
            assertEquals(0, pinField.textReadCount)
            assertEquals(DcompAbi.IME_PURPOSE_PASSWORD, backend.stateCalls.last().purpose)
            assertFalse(backend.stateCalls.last().hasSurrounding)
        } finally {
            pinJob.cancelAndJoin()
        }
        assertEquals(0, pinField.textReadCount)

        // Transition to an ordinary field: must only export ordinary field's own text
        val ordinaryField = FakeModernField(initialText = "hello world")
        val ordJob = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(ordinaryField) }
        try {
            yield()
            val last = backend.stateCalls.last()
            assertTrue(last.enabled && last.hasSurrounding)
            assertEquals(DcompAbi.IME_PURPOSE_NORMAL, last.purpose)
            assertEquals("hello world", last.surroundingText)
            assertTrue(backend.stateCalls.none { it.surroundingText.contains("Secret") || it.surroundingText.contains("847291") })
        } finally {
            ordJob.cancelAndJoin()
        }
    }

    @Test
    fun `secure field preedit then external selection then cancel preserves selected password under read tripwire`() = runBlocking {
        // Modern TextField2 secure field with strict plaintext read tripwire
        val backend = FakeImeBackend()
        val controller = NativeImeController(backend)
        val pwField = FakeModernField(
            initialText = "TopSecretPassword!42",
            imeOptions = ImeOptions(keyboardType = KeyboardType.Password),
            forbidTextRead = true,
        )

        val job = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(pwField) }
        try {
            yield()
            val sid = controller.currentSessionId
            assertEquals(0, pwField.textReadCount)

            // 1. Preedit while focused on secure field -> composition active, still 0 plaintext reads
            controller.onNativeImeUpdate(preeditUpdate(sid, "x", 1, 1))
            assertEquals("TopSecretPassword!42x", pwField.text)
            assertEquals(TextRange(20, 21), pwField.composition)
            assertEquals(0, pwField.textReadCount)

            // 2. Genuine cancel while composition is STILL active removes only the preedit
            controller.onNativeImeUpdate(clearUpdate(sid))
            assertEquals("TopSecretPassword!42", pwField.text)
            assertNull(pwField.composition)
            assertEquals(0, pwField.textReadCount)

            // 3a. Preedit -> frame renders (yield) -> external user selection clears composition ->
            //     snapshotFlow resets OS IME -> subsequent cancel / empty preedit preserves selected password!
            controller.onNativeImeUpdate(preeditUpdate(sid, "y", 1, 1))
            assertEquals("TopSecretPassword!42y", pwField.text)
            assertEquals(TextRange(20, 21), pwField.composition)
            yield()

            pwField.clearCompositionExternally()
            pwField.setSelectionExternally(TextRange(9, 17)) // selects "Password"
            yield()
            assertEquals(listOf(sid), backend.resetSessionIds)

            val setCompBeforeCancel = pwField.setComposingTextCallCount
            controller.onNativeImeUpdate(clearUpdate(sid))
            controller.onNativeImeUpdate(preeditUpdate(sid, "", -1, -1))
            assertEquals(setCompBeforeCancel, pwField.setComposingTextCallCount)
            assertEquals("TopSecretPassword!42y", pwField.text)
            assertEquals(TextRange(9, 17), pwField.selection)
            assertEquals(0, pwField.textReadCount)

            // 3b. Same-tick preedit -> external selection clears composition -> cancel arrives IMMEDIATELY
            //     BEFORE snapshotFlow yields (so hasActivePreedit hasn't been cleared by collector yet):
            //     real composition range lookup must still see null and preserve selected password!
            pwField.setSelectionExternally(TextRange(pwField.text.length))
            controller.onNativeImeUpdate(preeditUpdate(sid, "z", 1, 1))
            assertEquals("TopSecretPassword!42yz", pwField.text)
            assertEquals(TextRange(21, 22), pwField.composition)

            pwField.clearCompositionExternally()
            pwField.setSelectionExternally(TextRange(3, 9)) // selects "Secret"
            val setCompBeforeImmediateCancel = pwField.setComposingTextCallCount
            controller.onNativeImeUpdate(clearUpdate(sid))
            controller.onNativeImeUpdate(preeditUpdate(sid, "", -1, -1))
            assertEquals(setCompBeforeImmediateCancel, pwField.setComposingTextCallCount)
            assertEquals("TopSecretPassword!42yz", pwField.text)
            assertEquals(TextRange(3, 9), pwField.selection)
            assertEquals(0, pwField.textReadCount)
            assertTrue(backend.stateCalls.none { it.hasSurrounding || it.surroundingText.isNotEmpty() })
        } finally {
            job.cancelAndJoin()
        }

        // Legacy PlatformTextInputService secure field: preedit -> external selection via updateState -> cancel
        val legacyBackend = FakeImeBackend()
        val legacyController = NativeImeController(legacyBackend)
        val processor = EditProcessor()
        var currentValue = TextFieldValue("LegacySecret99", TextRange(14))
        processor.reset(currentValue, null)

        fun applyLegacy(cmds: List<EditCommand>) {
            currentValue = processor.apply(cmds)
            legacyController.legacyTextInputService.updateState(null, currentValue)
        }

        legacyController.legacyTextInputService.startInput(
            value = currentValue,
            imeOptions = ImeOptions(keyboardType = KeyboardType.Password),
            onEditCommand = ::applyLegacy,
            onImeActionPerformed = {},
        )
        val lsid = legacyController.currentSessionId

        legacyController.onNativeImeUpdate(preeditUpdate(lsid, "z", 1, 1))
        assertEquals("LegacySecret99z", currentValue.text)
        assertEquals(TextRange(14, 15), currentValue.composition)

        // External selection clears composition and reports via updateState
        currentValue = TextFieldValue("LegacySecret99z", TextRange(6, 12), composition = null)
        processor.reset(currentValue, null)
        legacyController.legacyTextInputService.updateState(null, currentValue)
        assertEquals(listOf(lsid), legacyBackend.resetSessionIds)

        // Subsequent cancel / empty preedit must NOT delete selected "Secret"
        legacyController.onNativeImeUpdate(clearUpdate(lsid))
        legacyController.onNativeImeUpdate(preeditUpdate(lsid, "", -1, -1))
        assertEquals("LegacySecret99z", currentValue.text)
        assertEquals(TextRange(6, 12), currentValue.selection)
        assertTrue(legacyBackend.stateCalls.none { it.hasSurrounding || it.surroundingText.isNotEmpty() })

        legacyController.legacyTextInputService.stopInput()
    }

    @Test
    fun `stale input-method session batches are dropped on editor switch`() = runBlocking {
        val backend = FakeImeBackend()
        val controller = NativeImeController(backend)

        val field1 = FakeModernField(initialText = "one")
        val job1 = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(field1) }
        val sid1 = controller.currentSessionId
        controller.onNativeImeUpdate(preeditUpdate(sid1, "か", 1, 1))
        assertEquals("oneか", field1.text)
        job1.cancelAndJoin()

        val field2 = FakeModernField(initialText = "two")
        val job2 = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(field2) }
        try {
            yield()
            val sid2 = controller.currentSessionId
            assertTrue(sid2 > sid1)

            // Late commit & preedit stamped with earlier session ID (or 0) must be dropped!
            controller.onNativeImeUpdate(commitUpdate(sid1, "STALE"))
            controller.onNativeImeUpdate(preeditUpdate(sid1, "STALE_PRE", 1, 1))
            controller.onNativeImeUpdate(commitUpdate(0L, "ZERO_SID"))
            assertEquals("two", field2.text)
            assertNull(field2.composition)

            // Valid batch stamped with sid2 applies cleanly
            controller.onNativeImeUpdate(commitUpdate(sid2, "!"))
            assertEquals("two!", field2.text)
        } finally {
            job2.cancelAndJoin()
        }
    }

    @Test
    fun `Escape preedit cancellation clears the composition and resets the OS IME only while composing`() = runBlocking {
        val backend = FakeImeBackend()
        val controller = NativeImeController(backend)
        assertFalse(controller.cancelPreedit(), "no session: nothing to cancel")

        val field = FakeModernField(initialText = "ab", initialSelection = TextRange(1))
        val job = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(field) }
        try {
            yield()
            val sid = controller.currentSessionId
            assertFalse(controller.cancelPreedit(), "no preedit: Escape goes on to the scene")
            assertTrue(backend.resetSessionIds.isEmpty())

            controller.onNativeImeUpdate(preeditUpdate(sid, "か", 1, 1))
            assertEquals("aかb", field.text)
            assertTrue(controller.cancelPreedit())
            assertEquals("ab", field.text)
            assertNull(field.composition)
            assertEquals(TextRange(1), field.selection)
            assertEquals(listOf(sid), backend.resetSessionIds)
            yield()
            assertFalse(controller.cancelPreedit(), "the next Escape is an ordinary key")
            assertEquals(listOf(sid), backend.resetSessionIds)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun `Windows external composition end triggers reset without duplicating committed text`() = runBlocking {
        // Simulate Windows bug regression: Compose ends composition externally -> controller calls
        // resetIme(sid). With CPS_CANCEL + callback suppression, native does NOT emit GCS_RESULTSTR.
        // Also verify normal COMMIT + trailing CLEAR_PREEDIT never calls resetIme or duplicates text.
        var lateResultDelivered = false
        lateinit var controller: NativeImeController
        val backend = FakeImeBackend(onResetHook = { resetSid ->
            // Verify reset targets the exact active session and that no commit is re-emitted
            assertEquals(controller.currentSessionId, resetSid)
            // Even if a stale session somehow fired a late commit, it cannot duplicate
            controller.onNativeImeUpdate(commitUpdate(resetSid - 1L, "漢字"))
            lateResultDelivered = true
        })
        controller = NativeImeController(backend)
        val field = FakeModernField(initialText = "Hi ")

        val job = launch(start = CoroutineStart.UNDISPATCHED) { controller.startInputMethod(field) }
        try {
            yield()
            val sid = controller.currentSessionId
            // Normal IME commit + trailing WM_IME_ENDCOMPOSITION -> no reset, inserted once
            controller.onNativeImeUpdate(preeditUpdate(sid, "かんじ", 3, 3))
            controller.onNativeImeUpdate(commitUpdate(sid, "漢字"))
            controller.onNativeImeUpdate(clearUpdate(sid))
            yield()
            assertEquals("Hi 漢字", field.text)
            assertTrue(backend.resetSessionIds.isEmpty())

            // External composition clear while composing (e.g. user clicked elsewhere in TextField):
            // Compose keeps "か" and clears composition -> resetIme(sid) cancels OS IME without re-inserting "か"
            controller.onNativeImeUpdate(preeditUpdate(sid, "か", 1, 1))
            yield()
            assertEquals("Hi 漢字か", field.text)
            field.clearCompositionExternally(moveCaretTo = 0)
            yield()
            assertTrue(lateResultDelivered)
            assertEquals(listOf(sid), backend.resetSessionIds)
            assertEquals("Hi 漢字か", field.text)
            assertEquals(TextRange(0, 0), field.selection)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun `legacy PlatformTextInputService shares atomic edit logic cursor-only move and password isolation`() {
        val backend = FakeImeBackend()
        val controller = NativeImeController(backend)
        val processor = EditProcessor()

        // 1. Legacy password field never exports plaintext
        val pwValue = TextFieldValue("LegacySecret99", TextRange(14))
        controller.legacyTextInputService.startInput(
            value = pwValue,
            imeOptions = ImeOptions(keyboardType = KeyboardType.Password),
            onEditCommand = {},
            onImeActionPerformed = {},
        )
        assertEquals(DcompAbi.IME_PURPOSE_PASSWORD, backend.stateCalls.last().purpose)
        assertFalse(backend.stateCalls.last().hasSurrounding)
        assertEquals("", backend.stateCalls.last().surroundingText)
        controller.legacyTextInputService.stopInput()

        // 2. Ordinary legacy field with atomic multi-event batch, cursor-only update, and selection safety
        var currentValue = TextFieldValue("a漢b", TextRange(2))
        processor.reset(currentValue, null)
        var editBatchCount = 0

        fun applyCommands(cmds: List<EditCommand>) {
            editBatchCount++
            currentValue = processor.apply(cmds)
            controller.legacyTextInputService.updateState(null, currentValue)
        }

        controller.legacyTextInputService.startInput(
            value = currentValue,
            imeOptions = ImeOptions(keyboardType = KeyboardType.Text),
            onEditCommand = ::applyCommands,
            onImeActionPerformed = {},
        )
        val sid = controller.currentSessionId
        assertEquals("a漢b", backend.stateCalls.last().surroundingText)

        controller.legacyTextInputService.notifyFocusedRect(Rect(50f, 60f, 52f, 84f))
        assertTrue(backend.stateCalls.last().hasCursorRect)

        // Preedit + atomic clear/delete/commit/preedit
        controller.onNativeImeUpdate(preeditUpdate(sid, "か", 1, 1))
        assertEquals("a漢かb", currentValue.text)

        val batchesBefore = editBatchCount
        controller.onNativeImeUpdate(
            NativeImeUpdateData(
                flags = DcompAbi.IME_FLAG_CLEAR_PREEDIT or
                    DcompAbi.IME_FLAG_DELETE_SURROUND or
                    DcompAbi.IME_FLAG_COMMIT or
                    DcompAbi.IME_FLAG_PREEDIT or
                    DcompAbi.IME_FLAG_PREEDIT_CURSOR,
                sessionId = sid,
                commitText = "字",
                preeditText = "てすと",
                deleteBeforeU16 = 1,
                deleteAfterU16 = 0,
                preeditCursorStart = 2,
                preeditCursorEnd = 2,
            )
        )
        assertEquals(batchesBefore + 1, editBatchCount)
        assertEquals("a字てすとb", currentValue.text)
        assertEquals(TextRange(2, 5), currentValue.composition)
        assertEquals(TextRange(4, 4), currentValue.selection)
        assertTrue(backend.stateCalls.last().fromIme)
        assertEquals("a字b", backend.stateCalls.last().surroundingText)

        // Cursor-only update moves caret inside "てすと" without replacing text
        controller.onNativeImeUpdate(
            NativeImeUpdateData(
                flags = DcompAbi.IME_FLAG_PREEDIT_CURSOR,
                sessionId = sid,
                commitText = "",
                preeditText = "",
                deleteBeforeU16 = 0,
                deleteAfterU16 = 0,
                preeditCursorStart = 1,
                preeditCursorEnd = 1,
            )
        )
        assertEquals("a字てすとb", currentValue.text)
        assertEquals(TextRange(2, 5), currentValue.composition)
        assertEquals(TextRange(3, 3), currentValue.selection)

        // Cancel composition, then verify spurious empty preedit preserves a normal selection
        controller.onNativeImeUpdate(clearUpdate(sid))
        assertEquals("a字b", currentValue.text)
        assertNull(currentValue.composition)

        currentValue = TextFieldValue("a字b", TextRange(1, 2))
        processor.reset(currentValue, null)
        controller.legacyTextInputService.updateState(null, currentValue)
        controller.onNativeImeUpdate(preeditUpdate(sid, "", -1, -1))
        assertEquals("a字b", currentValue.text)
        assertEquals(TextRange(1, 2), currentValue.selection)

        controller.legacyTextInputService.stopInput()
        assertFalse(backend.stateCalls.last().enabled)
        assertTrue(backend.stateCalls.none { it.surroundingText.contains("LegacySecret") })
    }

    @Test
    fun `extractSurroundingSnippet collapses active composition and preserves surrogate boundaries`() {
        val collapsed = extractSurroundingSnippet(
            fullText = "a漢かb",
            selection = TextRange(3, 3),
            composition = TextRange(2, 3),
        )
        assertEquals(SurroundingSnippet("a漢b", 2, 2), collapsed)

        assertEquals(DcompAbi.IME_PURPOSE_PASSWORD, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Password)))
        assertEquals(DcompAbi.IME_PURPOSE_PASSWORD, mapImePurpose(ImeOptions(keyboardType = KeyboardType.NumberPassword)))
        assertEquals(DcompAbi.IME_PURPOSE_NUMBER, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Number)))
        assertEquals(DcompAbi.IME_PURPOSE_EMAIL, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Email)))
        assertEquals(DcompAbi.IME_PURPOSE_URL, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Uri)))
        assertEquals(DcompAbi.IME_PURPOSE_PHONE, mapImePurpose(ImeOptions(keyboardType = KeyboardType.Phone)))

        val extB = "\uD840\uDC00"
        val big = extB.repeat(100)
        val snippet = extractSurroundingSnippet(big, TextRange(100, 100), composition = null, maxHalfChars = 5)
        assertFalse(Character.isLowSurrogate(snippet.text.first()))
        assertFalse(Character.isHighSurrogate(snippet.text.last()))
        assertEquals(0, snippet.text.length % 2)
        assertEquals(snippet.cursorUtf16, snippet.anchorUtf16)
        assertTrue(snippet.cursorUtf16 in 0..snippet.text.length)
    }
}
