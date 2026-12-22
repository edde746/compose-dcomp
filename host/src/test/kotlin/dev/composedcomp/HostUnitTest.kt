package dev.composedcomp

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.nativeKeyLocation
import dev.composedcomp.internal.Win32InputTranslator
import dev.composedcomp.internal.Win32OutOfFrameExecutor
import dev.composedcomp.internal.Win32UiDispatcher
import dev.composedcomp.internal.checkShimsActive
import dev.composedcomp.internal.validateAndNormalizeUri
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HostUnitTest {

    @Test
    fun `Win32InputTranslator avoids AWT VK collisions and maps extended keys`() {
        // VK_F16 (0x7F) must not collide with AWT VK_DELETE (0x7F), and must encode nativeKeyCode in the low
        // 32 bits + KEY_LOCATION_STANDARD (1) in the high 32 bits.
        val f16 = Win32InputTranslator.toComposeKey(0x7F, 1)
        assertEquals(Key(0xF003, 1), f16)
        assertEquals(0xF003, f16.nativeKeyCode)
        assertEquals(1, f16.nativeKeyLocation)
        assertTrue(f16 != Key.Delete)
        assertEquals(Key.Delete, Win32InputTranslator.toComposeKey(0x2E, 1))

        // VK_HELP (0x2F) must not collide with AWT VK_SLASH (0x2F)
        assertEquals(Key.Help, Win32InputTranslator.toComposeKey(0x2F, 1))
        assertEquals(Key.Slash, Win32InputTranslator.toComposeKey(0xBF, 1))

        // Explicit L/R modifier VKs
        assertEquals(Key.ShiftLeft, Win32InputTranslator.toComposeKey(0xA0, 2))
        assertEquals(Key.ShiftRight, Win32InputTranslator.toComposeKey(0xA1, 3))
        assertEquals(Key.CtrlLeft, Win32InputTranslator.toComposeKey(0xA2, 2))
        assertEquals(Key.CtrlRight, Win32InputTranslator.toComposeKey(0xA3, 3))
        assertEquals(Key.AltLeft, Win32InputTranslator.toComposeKey(0xA4, 2))
        assertEquals(Key.AltRight, Win32InputTranslator.toComposeKey(0xA5, 3))

        // F13..F24 & media/remote keys
        assertEquals(Key(0xF00B, 1), Win32InputTranslator.toComposeKey(0x87, 1))
        assertEquals(Key.Back, Win32InputTranslator.toComposeKey(0xA6, 1))
        assertEquals(Key.Forward, Win32InputTranslator.toComposeKey(0xA7, 1))
        assertEquals(Key.Refresh, Win32InputTranslator.toComposeKey(0xA8, 1))
        assertEquals(Key.VolumeMute, Win32InputTranslator.toComposeKey(0xAD, 1))
        assertEquals(Key.VolumeDown, Win32InputTranslator.toComposeKey(0xAE, 1))
        assertEquals(Key.VolumeUp, Win32InputTranslator.toComposeKey(0xAF, 1))
        assertEquals(Key.MediaNext, Win32InputTranslator.toComposeKey(0xB0, 1))
        assertEquals(Key.MediaPrevious, Win32InputTranslator.toComposeKey(0xB1, 1))
        assertEquals(Key.MediaStop, Win32InputTranslator.toComposeKey(0xB2, 1))
        assertEquals(Key.MediaPlayPause, Win32InputTranslator.toComposeKey(0xB3, 1))
        assertEquals(Key.MediaRewind, Win32InputTranslator.toComposeKey(0x1001, 1))
        assertEquals(Key.MediaFastForward, Win32InputTranslator.toComposeKey(0x1002, 1))

        assertEquals(Key.Unknown, Win32InputTranslator.toComposeKey(0xFF, 1))
    }

    @Test
    fun `Win32OutOfFrameExecutor drains FIFO on UI thread`() {
        val disp = Win32UiDispatcher(Thread.currentThread().threadId()) {}
        val oofe = Win32OutOfFrameExecutor(disp) { throw it }
        val order = mutableListOf<Int>()
        oofe.schedule { order.add(1) }
        oofe.schedule { order.add(2) }
        oofe.schedule { order.add(3) }
        oofe.drain()
        assertEquals(listOf(1, 2, 3), order)
    }

    @Test
    fun `every class the shim order check looks for exists and comes from the shims`() {
        checkShimsActive()
    }

    @Test
    fun `validateAndNormalizeUri allows only http https and mailto schemes`() {
        assertEquals("https://example.com/path?a=1", validateAndNormalizeUri("https://example.com/path?a=1"))
        assertEquals("http://localhost:8080/test", validateAndNormalizeUri("  http://localhost:8080/test  "))
        assertEquals("mailto:hello@example.com", validateAndNormalizeUri("mailto:hello@example.com"))

        val forbidden = listOf(
            "",
            "   ",
            "C:\\Windows\\System32\\cmd.exe",
            "\\\\fileserver\\share\\payload.exe",
            "file:///etc/passwd",
            "ms-msdt:/id",
            "javascript:alert(1)",
            "search-ms:query=test",
            "/usr/bin/sh",
        )
        for (bad in forbidden) {
            assertFailsWith<IllegalArgumentException>("Expected URI to be rejected: '$bad'") {
                validateAndNormalizeUri(bad)
            }
        }
    }
}
