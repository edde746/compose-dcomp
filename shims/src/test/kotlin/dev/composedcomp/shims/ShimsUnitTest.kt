package dev.composedcomp.shims

import androidx.compose.foundation.gestures.Win32ZeroAwtScrollConfig
import androidx.compose.foundation.text.input.internal.selection.ClipboardPasteState
import androidx.compose.foundation.text.isTypedEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.createPlatformClipboard
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.intl.isRtl
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShimsUnitTest {

    private class QueueUiDispatcher : CoroutineDispatcher() {
        val tasks = LinkedBlockingDeque<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.add(context to block)
        }

        fun runAll() {
            while (true) (tasks.poll() ?: return).second.run()
        }

        fun runNext() {
            checkNotNull(tasks.poll(5, TimeUnit.SECONDS)) { "No task was dispatched" }.second.run()
        }
    }

    @AfterTest
    fun resetHooks() {
        Win32RuntimeHooks.attachUiDispatcher(QueueUiDispatcher())
        Win32RuntimeHooks.detachUiDispatcher()
        Win32RuntimeHooks.isOnUiThread = null
        Win32RuntimeHooks.clipboardGetText = null
        Win32RuntimeHooks.clipboardSetText = null
        Win32RuntimeHooks.clipboardHasText = null
        Win32RuntimeHooks.lastWheelScrollLines = 3
        Win32RuntimeHooks.lastWheelIsPrecise = false
        Win32RuntimeHooks.lastWheelNotchPx = 1f
    }

    @Test
    fun `isTypedEvent accepts printable text and rejects control chars, surrogates and shortcuts`() {
        fun typed(cp: Int, alt: Boolean = false, ctrl: Boolean = false) =
            KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = cp, isAltPressed = alt, isCtrlPressed = ctrl).isTypedEvent

        assertTrue(typed('A'.code))
        assertTrue(typed(0x1F680))
        assertTrue(typed('@'.code, alt = true, ctrl = true), "AltGr arrives as Ctrl+Alt on Windows")
        assertFalse(typed(0x08))
        assertFalse(typed(0xD83D))
        assertFalse(typed('f'.code, alt = true))
        assertFalse(typed('c'.code, ctrl = true))
        assertFalse(KeyEvent(Key.A, KeyEventType.KeyDown, codePoint = 'a'.code).isTypedEvent)
    }

    @Test
    fun `isRtl prefers the explicit script over the language`() {
        for (tag in listOf("ar-EG", "he-IL", "uz-Arab", "ku-Arab")) assertTrue(Locale(tag).isRtl(), tag)
        for (tag in listOf("en-US", "ja-JP", "ku-Latn", "sd-Deva")) assertFalse(Locale(tag).isRtl(), tag)
    }

    @Test
    fun `touchpad deltas scroll one to one and wheel notches use the platform step`() {
        val windows = Win32ZeroAwtScrollConfig(isLinux = false)
        val linux = Win32ZeroAwtScrollConfig(isLinux = true)
        val bounds = IntSize(400, 900)

        assertEquals(Offset(-60f, -135f), windows.wheelScrollPx(Offset(1f, 1f), bounds))
        assertEquals(Offset(-60f, -90f), linux.wheelScrollPx(Offset(1f, 1f), bounds))

        Win32RuntimeHooks.lastWheelScrollLines = -1
        assertEquals(Offset(-400f, 900f), windows.wheelScrollPx(Offset(1f, -1f), bounds))

        Win32RuntimeHooks.lastWheelIsPrecise = true
        Win32RuntimeHooks.lastWheelNotchPx = 30f
        assertEquals(Offset(-3f, -15f), linux.wheelScrollPx(Offset(0.1f, 0.5f), bounds))
    }

    @Test
    fun `paste availability never reads clipboard contents`() = runBlocking {
        Win32RuntimeHooks.clipboardGetText = { error("transferred clipboard data") }
        Win32RuntimeHooks.clipboardHasText = { true }

        val state = ClipboardPasteState(createPlatformClipboard())
        assertFalse(state.hasText)
        state.update()
        assertTrue(state.hasText)
        assertTrue(state.hasClip)
    }

    @Test
    fun `unsupported clip payload is rejected without touching the clipboard and null clears it`() = runBlocking {
        val written = mutableListOf<String>()
        Win32RuntimeHooks.isOnUiThread = { true }
        Win32RuntimeHooks.clipboardSetText = { written += it }
        val clipboard = createPlatformClipboard()

        assertFailsWith<IllegalArgumentException> { clipboard.setClipEntry(ClipEntry(Any())) }
        assertEquals(emptyList(), written)

        clipboard.setClipEntry(ClipEntry("text"))
        clipboard.setClipEntry(null)
        assertEquals(listOf("text", ""), written)
    }

    @Test
    fun `clipboard access from another thread runs on the UI dispatcher`() {
        val ui = QueueUiDispatcher()
        val uiThread = Thread.currentThread()
        Win32RuntimeHooks.isOnUiThread = { Thread.currentThread() === uiThread }
        Win32RuntimeHooks.clipboardGetText = {
            check(Thread.currentThread() === uiThread)
            "from ui"
        }
        val scope = CoroutineScope(Dispatchers.Default)
        val clipboard = createPlatformClipboard()

        assertNull(runBlocking { scope.async { clipboard.getClipEntry() }.await() }, "no window, no clipboard")

        Win32RuntimeHooks.attachUiDispatcher(ui)
        val read = scope.async { clipboard.getClipEntry() }
        ui.runNext()
        assertEquals(Win32ClipText("from ui"), runBlocking { read.await() }?.nativeClipEntry)
    }

    @Test
    fun `Main work waits for a window and keeps FIFO order across attach`() {
        val order = mutableListOf<Int>()
        val scope = CoroutineScope(Dispatchers.Main)
        scope.launch { order += 1 }
        scope.launch { order += 2 }

        val ui = QueueUiDispatcher()
        Win32RuntimeHooks.attachUiDispatcher(ui)
        scope.launch { order += 3 }
        assertEquals(emptyList(), order)
        ui.runAll()
        assertEquals(listOf(1, 2, 3), order)
    }

    @Test
    fun `Main immediate runs in place only on the UI thread of a live window`() {
        val main = Dispatchers.Main.immediate
        Win32RuntimeHooks.isOnUiThread = { true }
        assertTrue(main.isDispatchNeeded(EmptyCoroutineContext))
        Win32RuntimeHooks.attachUiDispatcher(QueueUiDispatcher())
        assertFalse(main.isDispatchNeeded(EmptyCoroutineContext))
        Win32RuntimeHooks.isOnUiThread = { false }
        assertTrue(main.isDispatchNeeded(EmptyCoroutineContext))
    }

    @Test
    fun `a Main delay started in one window resumes in the next`() {
        val first = QueueUiDispatcher()
        val second = QueueUiDispatcher()
        var resumed = false

        Win32RuntimeHooks.attachUiDispatcher(first)
        val job: Job = CoroutineScope(Dispatchers.Main).launch {
            delay(50)
            resumed = true
        }
        first.runNext()
        Win32RuntimeHooks.detachUiDispatcher()
        Win32RuntimeHooks.attachUiDispatcher(second)
        second.runNext()

        assertTrue(resumed)
        assertTrue(job.isCompleted && !job.isCancelled)
    }

    @Test
    fun `Main work left in a closed window runs in the next one before newer work`() {
        val order = mutableListOf<String>()
        val first = QueueUiDispatcher()
        val scope = CoroutineScope(Dispatchers.Main)

        Win32RuntimeHooks.attachUiDispatcher(first)
        scope.launch { order += "left 1" }
        Dispatchers.Main.asExecutor().execute { order += "left 2" }
        CoroutineScope(first).launch { order += "window-owned" }

        Win32RuntimeHooks.detachUiDispatcher()
        scope.launch { order += "newer" }
        val requeued = first.tasks.map { (context, block) -> Win32RuntimeHooks.requeueMain(context, block) }
        assertEquals(listOf(true, true, false), requeued)

        val second = QueueUiDispatcher()
        Win32RuntimeHooks.attachUiDispatcher(second)
        second.runAll()
        assertEquals(listOf("left 1", "left 2", "newer"), order)
    }
}
