package dev.composedcomp.shims

import androidx.compose.foundation.text.input.internal.selection.ClipboardPasteState
import androidx.compose.foundation.text.isTypedEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.intl.isRtl
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ShimsUnitTest {

    @Test
    fun `isTypedEvent accepts printable ASCII and emoji and rejects control chars surrogates and Alt shortcuts`() {
        val printable = KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = 'A'.code)
        assertTrue(printable.isTypedEvent)

        val emoji = KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = 0x1F680)
        assertTrue(emoji.isTypedEvent)

        val backspaceCtrl = KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = 0x08)
        assertFalse(backspaceCtrl.isTypedEvent)

        val unpairedHighSurrogate = KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = 0xD83D)
        assertFalse(unpairedHighSurrogate.isTypedEvent)

        val unpairedLowSurrogate = KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = 0xDE80)
        assertFalse(unpairedLowSurrogate.isTypedEvent)

        val altShortcut = KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = 'f'.code, isAltPressed = true)
        assertFalse(altShortcut.isTypedEvent)

        val ctrlShortcut = KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = 'c'.code, isCtrlPressed = true)
        assertFalse(ctrlShortcut.isTypedEvent)

        val keyDownNotTyped = KeyEvent(Key.A, KeyEventType.KeyDown, codePoint = 'a'.code)
        assertFalse(keyDownNotTyped.isTypedEvent)
    }

    @Test
    fun `DesktopPlatformLocale isRtl respects explicit script tags`() {
        assertTrue(Locale("ar-EG").isRtl())
        assertTrue(Locale("he-IL").isRtl())
        assertTrue(Locale("uz-Arab").isRtl())
        assertTrue(Locale("ku-Arab").isRtl())

        assertFalse(Locale("en-US").isRtl())
        assertFalse(Locale("ja-JP").isRtl())
        assertFalse(Locale("ku-Latn").isRtl())
        assertFalse(Locale("ha-Latn").isRtl())
        assertFalse(Locale("sd-Deva").isRtl())
    }

    @Test
    fun `ClipboardPasteState honors injected Clipboard and has Compose $stable field`() = runBlocking {
        val stableField = ClipboardPasteState::class.java.getDeclaredField("\$stable")
        assertNotNull(stableField)

        var currentText: String? = null
        val fakeClipboard = object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry? = currentText?.let { ClipEntry(Win32ClipText(it)) }
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                currentText = (clipEntry?.nativeClipEntry as? Win32ClipText)?.text
            }
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override val nativeClipboard: Any get() = this
        }

        val pasteState = ClipboardPasteState(fakeClipboard)
        pasteState.update()
        assertFalse(pasteState.hasClip)
        assertFalse(pasteState.hasText)

        currentText = "hello"
        pasteState.update()
        assertTrue(pasteState.hasClip)
        assertTrue(pasteState.hasText)
    }

    @Test
    fun `Dispatchers Main resolves to zero-AWT Win32MainDispatcherFactory`() = runBlocking {
        val dispatches = AtomicInteger(0)
        val fakeUi = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatches.incrementAndGet()
                block.run()
            }
        }
        val prev = Win32RuntimeHooks.uiDispatcher
        Win32RuntimeHooks.uiDispatcher = fakeUi
        try {
            val res = withContext(Dispatchers.Main) { 42 }
            assertEquals(42, res)
            assertTrue(dispatches.get() >= 1)
        } finally {
            Win32RuntimeHooks.uiDispatcher = prev
        }
    }

    @Test
    fun `Dispatchers Main works cleanly via fallback executor when no window is active`() = runBlocking {
        val prevDispatcher = Win32RuntimeHooks.uiDispatcher
        val prevIsOnUi = Win32RuntimeHooks.isOnUiThread
        Win32RuntimeHooks.uiDispatcher = null
        Win32RuntimeHooks.isOnUiThread = null
        try {
            val res = withTimeout(5_000L) {
                withContext(Dispatchers.Main) {
                    delay(15L)
                    Thread.currentThread().name
                }
            }
            assertTrue(
                res.contains("compose-dcomp-main-fallback"),
                "Expected fallback daemon thread, got '$res'"
            )
        } finally {
            Win32RuntimeHooks.uiDispatcher = prevDispatcher
            Win32RuntimeHooks.isOnUiThread = prevIsOnUi
        }
    }
}
