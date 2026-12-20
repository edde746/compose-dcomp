package dev.composedcomp

import androidx.compose.ui.input.key.Key
import dev.composedcomp.internal.DcompAbi
import dev.composedcomp.internal.Win32InputTranslator
import dev.composedcomp.internal.Win32OutOfFrameExecutor
import dev.composedcomp.internal.Win32UiDispatcher
import kotlinx.coroutines.Runnable
import java.lang.foreign.MemoryLayout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostUnitTest {

    @Test
    fun `DcompAbi struct layouts match native C ABI sizes and offsets`() {
        assertEquals(64L, DcompAbi.EVENT_LAYOUT.byteSize())
        assertEquals(8L, DcompAbi.EVENT_LAYOUT.byteAlignment())
        assertEquals(48L, DcompAbi.EVENT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("timestamp_ms")))

        assertEquals(56L, DcompAbi.WINDOW_CONFIG_LAYOUT.byteSize())
        assertEquals(48L, DcompAbi.WINDOW_CONFIG_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("title_utf16")))

        assertEquals(56L, DcompAbi.D3D12_HANDLES_LAYOUT.byteSize())
        assertEquals(32L, DcompAbi.D3D12_HANDLES_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("adapter_ptr")))
        assertEquals(40L, DcompAbi.D3D12_HANDLES_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("device_ptr")))
        assertEquals(48L, DcompAbi.D3D12_HANDLES_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("command_queue_ptr")))

        assertEquals(88L, DcompAbi.GL_HANDLES_LAYOUT.byteSize())
        assertEquals(12L, DcompAbi.GL_HANDLES_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("dpi_scale")))
        assertEquals(40L, DcompAbi.GL_HANDLES_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("wl_display_ptr")))
        assertEquals(80L, DcompAbi.GL_HANDLES_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("get_proc_fn_ptr")))

        assertEquals(24L, DcompAbi.WINDOW_PLACEMENT_LAYOUT.byteSize())
        assertEquals(20L, DcompAbi.WINDOW_PLACEMENT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("mode")))
    }

    @Test
    fun `Win32InputTranslator avoids AWT VK collisions and maps extended keys`() {
        // Critical regression: VK_F16 (0x7F) must NOT collide with AWT VK_DELETE (0x7F)
        assertEquals(Key(0xF003L shl 32), Win32InputTranslator.toComposeKey(0x7F, 1))
        assertTrue(Win32InputTranslator.toComposeKey(0x7F, 1) != Key.Delete)
        assertEquals(Key.Delete, Win32InputTranslator.toComposeKey(0x2E, 1))

        // Critical regression: VK_HELP (0x2F) must NOT collide with AWT VK_SLASH (0x2F)
        assertEquals(Key.Help, Win32InputTranslator.toComposeKey(0x2F, 1))
        assertEquals(Key.Slash, Win32InputTranslator.toComposeKey(0xBF, 1))

        // Explicit L/R modifier VKs
        assertEquals(Key.ShiftLeft, Win32InputTranslator.toComposeKey(0xA0, 2))
        assertEquals(Key.ShiftRight, Win32InputTranslator.toComposeKey(0xA1, 3))
        assertEquals(Key.CtrlLeft, Win32InputTranslator.toComposeKey(0xA2, 2))
        assertEquals(Key.CtrlRight, Win32InputTranslator.toComposeKey(0xA3, 3))
        assertEquals(Key.AltLeft, Win32InputTranslator.toComposeKey(0xA4, 2))
        assertEquals(Key.AltRight, Win32InputTranslator.toComposeKey(0xA5, 3))

        // F13..F24 & media keys
        assertEquals(Key(0xF00BL shl 32), Win32InputTranslator.toComposeKey(0x87, 1))
        assertEquals(Key.MediaPlayPause, Win32InputTranslator.toComposeKey(0xB3, 1))

        // Unmapped VK returns Key.Unknown
        assertEquals(Key.Unknown, Win32InputTranslator.toComposeKey(0xFF, 1))
    }

    @Test
    fun `Win32UiDispatcher handles Long MAX_VALUE delay, cancellation, and bounded yield drains`() {
        val wakes = AtomicInteger(0)
        val disp = Win32UiDispatcher(
            uiThreadId = Thread.currentThread().threadId(),
            wakeWindow = { wakes.incrementAndGet() },
        )

        // delay(Long.MAX_VALUE) must NOT overflow and fire immediately!
        val firedInfinite = AtomicInteger(0)
        disp.invokeOnTimeout(Long.MAX_VALUE, Runnable { firedInfinite.incrementAndGet() }, EmptyCoroutineContext)
        assertFalse(disp.hasReadyWork())
        disp.drainDueTasks { throw it }
        assertEquals(0, firedInfinite.get())

        // Cancelled delayed task must never run
        val firedCancelled = AtomicInteger(0)
        val handle = disp.invokeOnTimeout(0L, Runnable { firedCancelled.incrementAndGet() }, EmptyCoroutineContext)
        handle.dispose()
        disp.drainDueTasks { throw it }
        assertEquals(0, firedCancelled.get())

        // Self-requeueing yield loop must be bounded per drainDueTasks call (no render starvation)
        val ticks = AtomicInteger(0)
        lateinit var loopTask: Runnable
        loopTask = Runnable {
            if (ticks.incrementAndGet() < 1000) {
                disp.dispatch(EmptyCoroutineContext, loopTask)
            }
        }
        disp.dispatch(EmptyCoroutineContext, loopTask)
        disp.drainDueTasks { throw it }
        assertTrue(ticks.get() in 1..512, "Expected bounded wave drain, got ${ticks.get()}")

        // Shutdown stops future wakes
        val wakesBefore = wakes.get()
        disp.shutdown()
        disp.dispatch(EmptyCoroutineContext, Runnable {})
        assertEquals(wakesBefore, wakes.get())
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
    fun `DirectCompositionConfig and setIconBgra reject invalid and overflowing dimensions`() {
        assertFailsWith<IllegalArgumentException> { DirectCompositionConfig(widthDp = 0, heightDp = 100) }
        assertFailsWith<IllegalArgumentException> { DirectCompositionConfig(widthDp = 100, heightDp = -5) }

        val state = DirectCompositionWindowState()
        // 65536 * 65536 * 4 overflows 32-bit Int to 0 -> MUST be rejected!
        assertFailsWith<IllegalArgumentException> {
            state.setIconBgra(ByteArray(16), width = 65536, height = 65536)
        }
        assertFailsWith<IllegalArgumentException> {
            state.setIconBgra(ByteArray(4), width = 2, height = 2)
        }
    }
}
