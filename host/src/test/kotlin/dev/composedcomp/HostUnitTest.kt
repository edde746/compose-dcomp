package dev.composedcomp

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.nativeKeyLocation
import dev.composedcomp.internal.DcompAbi
import dev.composedcomp.internal.Win32InputTranslator
import dev.composedcomp.internal.Win32OutOfFrameExecutor
import dev.composedcomp.internal.Win32UiDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HostUnitTest {

    @Test
    fun `DcompAbi struct layouts match native C ABI sizes and offsets`() {
        assertEquals(64L, DcompAbi.EVENT_LAYOUT.byteSize())
        assertEquals(8L, DcompAbi.EVENT_LAYOUT.byteAlignment())
        assertEquals(48L, DcompAbi.EVENT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("timestamp_ms")))

        assertEquals(64L, DcompAbi.WINDOW_CONFIG_LAYOUT.byteSize())
        assertEquals(48L, DcompAbi.WINDOW_CONFIG_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("title_utf16")))
        assertEquals(56L, DcompAbi.WINDOW_CONFIG_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("initial_placement")))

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
        // Critical regression: VK_F16 (0x7F) must NOT collide with AWT VK_DELETE (0x7F),
        // and must encode nativeKeyCode in low 32 bits + KEY_LOCATION_STANDARD (1) in high 32 bits.
        val f16 = Win32InputTranslator.toComposeKey(0x7F, 1)
        assertEquals(Key(0xF003, 1), f16)
        assertEquals(0xF003, f16.nativeKeyCode)
        assertEquals(1, f16.nativeKeyLocation)
        assertTrue(f16 != Key.Delete)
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

        // F13..F24 & media/remote keys
        val f24 = Win32InputTranslator.toComposeKey(0x87, 1)
        assertEquals(Key(0xF00B, 1), f24)
        assertEquals(0xF00B, f24.nativeKeyCode)
        assertEquals(1, f24.nativeKeyLocation)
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
        assertFailsWith<IllegalArgumentException> {
            DirectCompositionConfig(
                initialPlacement = WindowPlacementSnapshot(0, 0, 0, 400, WindowPlacementMode.Normal)
            )
        }
        assertFailsWith<IllegalArgumentException> {
            DirectCompositionConfig(
                initialPlacement = WindowPlacementSnapshot(0, 0, 400, -1, WindowPlacementMode.Normal)
            )
        }

        val state = DirectCompositionWindowState()
        assertEquals(WindowSystemTheme.Unknown, state.systemTheme)
        assertTrue(state.isVisible)
        assertTrue(state.doubleClickSizePx.width > 0 && state.doubleClickSizePx.height > 0)
        // 65536 * 65536 * 4 overflows 32-bit Int to 0 -> MUST be rejected!
        assertFailsWith<IllegalArgumentException> {
            state.setIconBgra(ByteArray(16), width = 65536, height = 65536)
        }
        assertFailsWith<IllegalArgumentException> {
            state.setIconBgra(ByteArray(4), width = 2, height = 2)
        }
        assertFailsWith<IllegalArgumentException> {
            state.setIconBgra(ByteArray(4), width = 2, height = 2, size = WindowIconSize.Small)
        }
    }

    @Test
    fun `setIconBgra hands the native window the icon size asked for, both by default`() {
        val state = DirectCompositionWindowState()
        assertEquals(WindowSystemTheme.Unknown, state.shellTheme)
        val sizes = mutableListOf<WindowIconSize>()
        state.onSetIconBgra = { _, _, _, size -> sizes += size }
        state.setIconBgra(ByteArray(4), width = 1, height = 1)
        state.setIconBgra(ByteArray(4), width = 1, height = 1, size = WindowIconSize.Small)
        state.setIconBgra(ByteArray(4), width = 1, height = 1, size = WindowIconSize.Big)
        assertEquals(listOf(WindowIconSize.Both, WindowIconSize.Small, WindowIconSize.Big), sizes)
        state.updateShellTheme(WindowSystemTheme.Light)
        state.updateSystemTheme(WindowSystemTheme.Dark)
        assertEquals(WindowSystemTheme.Light, state.shellTheme, "the shell's scheme is kept apart from the apps'")
    }

    @Test
    fun `Win32UiDispatcher cancels coroutines cleanly on and after shutdown instead of hanging`() = runBlocking {
        val disp = Win32UiDispatcher(Thread.currentThread().threadId()) {}
        val bodyExecutedAfterShutdown = AtomicBoolean(false)

        // 1. Coroutine suspended in delay() on disp must be cancelled when shutdown() runs
        val delayedJob = launch(disp) {
            delay(10_000L)
            bodyExecutedAfterShutdown.set(true)
        }
        disp.drainDueTasks { throw it }

        disp.shutdown()

        withTimeout(3_000L) {
            delayedJob.join()
        }
        assertTrue(delayedJob.isCancelled)
        assertFalse(bodyExecutedAfterShutdown.get())

        // 2. withContext(disp) dispatched AFTER shutdown() must cancel cleanly rather than hanging
        assertFailsWith<CancellationException> {
            withTimeout(3_000L) {
                withContext(disp) {
                    bodyExecutedAfterShutdown.set(true)
                }
            }
        }
        assertFalse(bodyExecutedAfterShutdown.get())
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

    @Test
    fun `Win32PointerIcons None and ProGuard rules match real reflection and FFM signatures`() {
        assertTrue(Win32PointerIcons.None != Win32PointerIcons.Default)
        assertEquals(5, DcompAbi.ABI_VERSION)

        val cl = DirectCompositionConfig::class.java.classLoader
        val hostRules = cl.getResourceAsStream("META-INF/proguard/compose-dcomp-host.pro")
            ?.bufferedReader()?.use { it.readText() }
        assertTrue(!hostRules.isNullOrBlank())
        assertTrue(hostRules.contains("EventUpcallBridge"))
        assertTrue(hostRules.contains("SyncResizeUpcallBridge"))
        assertTrue(hostRules.contains("public static kotlin.coroutines.CoroutineContext getPostDelayedDispatcher();"))
        assertFalse(hostRules.contains("CoroutineDispatcher getPostDelayedDispatcher"))

        val shimsRules = cl.getResourceAsStream("META-INF/proguard/compose-dcomp-shims.pro")
            ?.bufferedReader()?.use { it.readText() }
        assertTrue(!shimsRules.isNullOrBlank())
        assertTrue(shimsRules.contains("Win32MainDispatcherFactory"))
        assertTrue(shimsRules.contains("public static kotlin.coroutines.CoroutineContext getPostDelayedDispatcher();"))
        assertFalse(shimsRules.contains("CoroutineDispatcher getPostDelayedDispatcher"))

        // Verify every reflectively bound class/method signature named in ProGuard rules actually exists
        val actualsMethod = Class.forName("androidx.compose.ui.Actuals_desktopKt")
            .getDeclaredMethod("getPostDelayedDispatcher")
        assertEquals(CoroutineContext::class.java, actualsMethod.returnType)

        val eventUpcall = Class.forName("dev.composedcomp.internal.DcompNative\$EventUpcallBridge")
            .getDeclaredMethod("invoke", MemorySegment::class.java, MemorySegment::class.java)
        assertEquals(Void.TYPE, eventUpcall.returnType)

        val resizeUpcall = Class.forName("dev.composedcomp.internal.DcompNative\$SyncResizeUpcallBridge")
            .getDeclaredMethod(
                "invoke",
                MemorySegment::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            )
        assertEquals(Void.TYPE, resizeUpcall.returnType)

        val skikoLibClass = Class.forName("org.jetbrains.skiko.Library")
        assertNotNull(skikoLibClass.getDeclaredField("INSTANCE"))
        assertEquals(Void.TYPE, skikoLibClass.getDeclaredMethod("load").returnType)
    }
}
