package dev.composedcomp.internal

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.allCaps
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class NativeImeControllerTest {

    private class FakeImeBackend(override val usesSurroundingText: Boolean) : NativeImeBackend {
        val states = mutableListOf<NativeImeStateData>()
        val resets = mutableListOf<Long>()
        val sessionId: Long get() = states.last().sessionId
        val surrounding: SurroundingSnippet
            get() = states.last { it.hasSurrounding }
                .run { SurroundingSnippet(surroundingText, surroundingCursor, surroundingAnchor) }

        override fun setImeState(state: NativeImeStateData) {
            states += state
        }

        override fun resetIme(sessionId: Long) {
            resets += sessionId
        }
    }

    private class QueueDispatcher : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue += block
        }

        fun drain() {
            while (true) (queue.poll() ?: return).run()
        }
    }

    /** A real Compose scene whose platform context routes text input to a [NativeImeController]. */
    private class ImeScene(
        usesSurroundingText: Boolean = true,
        requestFocus: Boolean = true,
        content: @Composable (Modifier) -> Unit,
    ) : AutoCloseable {
        init {
            registerSkikoComposeImplementation()
        }

        val backend = FakeImeBackend(usesSurroundingText)
        private val controller = NativeImeController(backend)
        private val dispatcher = QueueDispatcher()
        private val recomposer = FrameRecomposer(dispatcher)
        private val canvas = Canvas(ImageBitmap(SIZE.width, SIZE.height))
        private var timeMillis = 0L
        private val scene = CanvasLayersComposeScene(
            frameRecomposer = recomposer,
            size = SIZE,
            platformContext = object : PlatformContext by PlatformContext.Empty() {
                override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing =
                    controller.startInputMethod(request)
            },
        )

        init {
            scene.setContent {
                val focus = remember { FocusRequester() }
                content(Modifier.fillMaxWidth().focusRequester(focus))
                LaunchedEffect(Unit) { if (requestFocus) focus.requestFocus() }
            }
            settle()
        }

        fun settle() = repeat(4) {
            timeMillis += 16
            dispatcher.drain()
            recomposer.performFrame(timeMillis * 1_000_000)
            scene.measureAndLayout()
            scene.draw(canvas)
        }

        fun pressEscape(): Boolean = controller.cancelPreedit()

        fun clickAtTextStart() {
            timeMillis += 1_000
            for ((type, buttons) in listOf(
                PointerEventType.Press to PointerButtons(isPrimaryPressed = true),
                PointerEventType.Release to PointerButtons(),
            )) {
                scene.sendPointerEvent(
                    type, Offset(1f, 5f), timeMillis = timeMillis, buttons = buttons, button = PointerButton.Primary,
                )
            }
        }

        fun update(
            commit: String? = null,
            preedit: String? = null,
            cursor: Int? = null,
            clear: Boolean = false,
            deleteBefore: Int = 0,
            deleteAfter: Int = 0,
            sessionId: Long = backend.sessionId,
        ) {
            var flags = 0
            if (clear) flags = flags or DcompAbi.IME_FLAG_CLEAR_PREEDIT
            if (deleteBefore > 0 || deleteAfter > 0) flags = flags or DcompAbi.IME_FLAG_DELETE_SURROUND
            if (commit != null) flags = flags or DcompAbi.IME_FLAG_COMMIT
            if (preedit != null) flags = flags or DcompAbi.IME_FLAG_PREEDIT
            if (cursor != null) flags = flags or DcompAbi.IME_FLAG_PREEDIT_CURSOR
            controller.onNativeImeUpdate(
                NativeImeUpdateData(
                    flags = flags,
                    sessionId = sessionId,
                    commitText = commit ?: "",
                    preeditText = preedit ?: "",
                    deleteBeforeU16 = deleteBefore,
                    deleteAfterU16 = deleteAfter,
                    preeditCursorStart = cursor ?: -1,
                    preeditCursorEnd = cursor ?: -1,
                )
            )
        }

        override fun close() {
            scene.close()
            recomposer.close()
            dispatcher.drain()
        }

        private companion object {
            val SIZE = IntSize(400, 100)
        }
    }

    /** One interface over both kinds of Compose text field. */
    private abstract class Field {
        var keyboardOptions by mutableStateOf(KeyboardOptions.Default)
        abstract val text: String
        abstract val selection: TextRange
        abstract val composition: TextRange?

        @Composable
        abstract fun Content(modifier: Modifier)
    }

    private class StateField(
        text: String,
        selection: TextRange,
        private val transformation: InputTransformation? = null,
    ) : Field() {
        val state = TextFieldState(text, selection)
        override val text get() = state.text.toString()
        override val selection get() = state.selection
        override val composition get() = state.composition

        @Composable
        override fun Content(modifier: Modifier) =
            BasicTextField(state, modifier, inputTransformation = transformation, keyboardOptions = keyboardOptions)
    }

    private class ValueField(
        text: String,
        selection: TextRange,
        private val filter: (TextFieldValue) -> TextFieldValue = { it },
    ) : Field() {
        var value by mutableStateOf(TextFieldValue(text, selection))
        override val text get() = value.text
        override val selection get() = value.selection
        override val composition get() = value.composition

        @Composable
        override fun Content(modifier: Modifier) =
            BasicTextField(value, { value = filter(it) }, modifier, keyboardOptions = keyboardOptions)
    }

    private class StringField : Field() {
        override var text by mutableStateOf("")
        override val selection get() = error("owned by Compose")
        override val composition get() = error("owned by Compose")

        @Composable
        override fun Content(modifier: Modifier) =
            BasicTextField(text, { text = it }, modifier, keyboardOptions = keyboardOptions)
    }

    private fun withBothFields(
        text: String,
        selection: TextRange = TextRange(text.length),
        block: ImeScene.(Field) -> Unit,
    ) {
        for (field in listOf(StateField(text, selection), ValueField(text, selection))) {
            ImeScene { field.Content(it) }.use { it.block(field) }
        }
    }

    @Test
    fun `an update applies clear, delete, commit, preedit and caret in order`() =
        withBothFields("a漢b", TextRange(2)) { field ->
            update(preedit = "か", cursor = 1)
            assertEquals("a漢かb", field.text)
            settle()
            assertEquals(SurroundingSnippet("a漢b", 2, 2), backend.surrounding)

            update(clear = true, deleteBefore = 1, commit = "字", preedit = "ねご", cursor = 1)
            assertEquals("a字ねごb", field.text)
            assertEquals(TextRange(2, 4), field.composition)
            assertEquals(TextRange(3), field.selection)
            assertEquals(SurroundingSnippet("a字b", 2, 2), backend.surrounding)
            assertTrue(backend.states.last().fromIme)

            val pushes = backend.states.count { it.hasSurrounding }
            settle()
            assertEquals(pushes, backend.states.count { it.hasSurrounding }, "the editor must not echo the IME's edit")

            update(cursor = 0)
            settle()
            assertEquals(TextRange(2), field.selection)
            assertEquals(TextRange(2, 4), field.composition)

            update(clear = true)
            assertEquals("a字b", field.text)
            assertNull(field.composition)
            assertTrue(backend.resets.isEmpty())
        }

    @Test
    fun `a composition grows and commits across recompositions in every field kind`() {
        for (field in listOf(StateField("", TextRange.Zero), ValueField("", TextRange.Zero), StringField())) {
            ImeScene { field.Content(it) }.use { scene ->
                for (preedit in listOf("k", "か", "かn", "かん")) {
                    scene.update(preedit = preedit, cursor = preedit.length)
                    scene.settle()
                    assertEquals(preedit, field.text)
                }
                scene.update(commit = "漢")
                scene.settle()
                assertEquals("漢", field.text)
                assertTrue(scene.backend.resets.isEmpty())
            }
        }
    }

    @Test
    fun `clearing a preedit that does not exist keeps the selected text`() =
        withBothFields("abc", TextRange(1, 2)) { field ->
            update(clear = true)
            assertEquals("abc", field.text)
            assertEquals(TextRange(1, 2), field.selection)
        }

    @Test
    fun `delete surrounding removes whole surrogate pairs on both sides of the selection`() =
        withBothFields("x\uD840\uDC00[s]\uD83D\uDE00y", TextRange(3, 6)) { field ->
            update(deleteBefore = 2, deleteAfter = 2)
            assertEquals("x[s]y", field.text)
            assertEquals(TextRange(1, 4), field.selection)

            update(deleteBefore = 99, deleteAfter = 99, commit = "新")
            assertEquals("新", field.text)
            assertEquals(TextRange(1), field.selection)
        }

    @Test
    fun `an input transformation that rewrites the preedit does not duplicate it`() {
        val fields = listOf(
            StateField("", TextRange.Zero, InputTransformation.allCaps(Locale("en"))),
            ValueField("", TextRange.Zero) { it.copy(text = it.text.uppercase()) },
        )
        for (field in fields) {
            ImeScene { field.Content(it) }.use { scene ->
                scene.update(preedit = "n", cursor = 1)
                scene.settle()
                assertEquals("N", field.text)
                assertEquals(listOf(scene.backend.sessionId), scene.backend.resets)

                // The cancelled native composition starts over with the next key only.
                scene.update(preedit = "i", cursor = 1)
                scene.settle()
                assertEquals("NI", field.text)
            }
        }
    }

    @Test
    fun `clicking elsewhere in the field finishes the composition`() = withBothFields("abc ") { field ->
        update(preedit = "か", cursor = 1)
        settle()
        clickAtTextStart()
        settle()
        assertEquals("abc か", field.text)
        assertNull(field.composition)
        assertEquals(TextRange(0), field.selection)
        assertEquals(listOf(backend.sessionId), backend.resets)

        update(preedit = "き", cursor = 1)
        assertEquals("きabc か", field.text)
    }

    @Test
    fun `Escape discards the preedit and resets the native IME only while composing`() {
        ImeScene(requestFocus = false) { }.use { assertFalse(it.pressEscape(), "no session: nothing to cancel") }
        withBothFields("ab", TextRange(1)) { field ->
            assertFalse(pressEscape(), "no preedit: Escape goes on to the scene")
            assertTrue(backend.resets.isEmpty())

            update(preedit = "か", cursor = 1)
            assertEquals("aかb", field.text)
            // TextFieldValue fields ignore a change back to the value they last composed.
            settle()
            assertTrue(pressEscape())
            assertEquals("ab", field.text)
            assertNull(field.composition)
            assertEquals(TextRange(1), field.selection)
            assertEquals(listOf(backend.sessionId), backend.resets)

            settle()
            assertFalse(pressEscape(), "the next Escape is an ordinary key")
            assertEquals(listOf(backend.sessionId), backend.resets)
        }
    }

    @Test
    fun `an update that races a click is dropped with its composition`() {
        val field = StateField("abc ", TextRange(4))
        ImeScene { field.Content(it) }.use { scene ->
            scene.update(preedit = "か", cursor = 1)
            field.state.edit { selection = TextRange(0) }
            scene.update(commit = "漢")
            assertEquals("abc か", field.text)
            assertEquals(listOf(scene.backend.sessionId), scene.backend.resets)
        }
    }

    @Test
    fun `changing keyboard options mid-composition keeps the composed text`() = withBothFields("") { field ->
        val firstSession = backend.sessionId
        update(preedit = "k", cursor = 1)
        field.keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send)
        settle()
        assertNotEquals(firstSession, backend.sessionId)
        assertNull(field.composition)

        update(commit = "stale", sessionId = firstSession)
        update(preedit = "あ", cursor = 1)
        assertEquals("kあ", field.text)
    }

    @Test
    fun `password text is never exported`() {
        val state = TextFieldState("TopSecret")
        val value = mutableStateOf(TextFieldValue("TopSecret", TextRange(9)))
        val fields = listOf<Pair<@Composable (Modifier) -> Unit, () -> String>>(
            Pair({ BasicSecureTextField(state, it) }, { state.text.toString() }),
            Pair({
                BasicTextField(
                    value.value,
                    { new -> value.value = new },
                    it,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
            }, { value.value.text }),
        )
        for ((content, text) in fields) {
            ImeScene(content = content).use { scene ->
                scene.update(preedit = "x", cursor = 1)
                scene.settle()
                scene.update(clear = true, commit = "!")
                scene.settle()
                assertEquals("TopSecret!", text())
                val states = scene.backend.states.filter { it.enabled }
                assertTrue(states.all { it.purpose == DcompAbi.IME_PURPOSE_PASSWORD })
                assertTrue(states.none { it.hasSurrounding || it.surroundingText.isNotEmpty() })
            }
        }
    }

    @Test
    fun `surrounding text is not extracted for a backend that ignores it`() {
        val field = StateField("abc", TextRange(3))
        ImeScene(usesSurroundingText = false) { field.Content(it) }.use { scene ->
            scene.update(commit = "d")
            scene.settle()
            assertEquals("abcd", field.text)
            assertTrue(scene.backend.states.any { it.hasCursorRect })
            assertTrue(scene.backend.states.none { it.hasSurrounding })
        }
    }

    @Test
    fun `leaving the field disables the native session`() {
        val field = StateField("abc", TextRange(3))
        var shown by mutableStateOf(true)
        ImeScene { if (shown) field.Content(it) }.use { scene ->
            assertTrue(scene.backend.states.last().enabled)
            shown = false
            scene.settle()
            assertFalse(scene.backend.states.last().enabled)
        }
    }

    @Test
    fun `snippet omits the composition and stays bounded without splitting surrogates`() {
        assertEquals(
            SurroundingSnippet("a漢b", 2, 2),
            extractSurroundingSnippet("a漢かb", TextRange(3), TextRange(2, 3)),
        )

        // Odd offsets put every window edge inside a pair; the composition sits right of the window start.
        val pair = "\uD840\uDC00"
        val text = "x" + pair.repeat(2_000) + "か" + pair.repeat(2_000)
        val snippet = extractSurroundingSnippet(text, TextRange(4_002), TextRange(4_001, 4_002))
        assertFalse(snippet.text.first().isLowSurrogate())
        assertFalse(snippet.text.last().isHighSurrogate())
        assertFalse('か' in snippet.text)

        val all = extractSurroundingSnippet(text, TextRange(0, text.length), null)
        assertTrue(all.text.length <= 2_050)
        assertEquals(all.text.length, all.cursorUtf16)
        assertEquals(0, all.anchorUtf16)
        assertTrue(text.endsWith(all.text))
    }
}
