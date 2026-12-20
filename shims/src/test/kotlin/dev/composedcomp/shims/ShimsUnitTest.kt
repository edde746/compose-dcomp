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
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class ShimsUnitTest {

    private class ScheduledTimeout(
        val delayMs: Long,
        val block: Runnable,
        var disposed: Boolean = false,
    ) : DisposableHandle {
        var onDispose: (() -> Unit)? = null
        override fun dispose() {
            if (!disposed) {
                disposed = true
                onDispose?.invoke()
            }
        }
    }

    private open class FakeDelayUiDispatcher : CoroutineDispatcher(), Delay {
        val immediateQueue = ArrayDeque<Runnable>()
        val scheduledTimeouts = mutableListOf<ScheduledTimeout>()
        val disposedTimeoutCount = AtomicInteger(0)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(immediateQueue) {
                immediateQueue.addLast(block)
            }
        }

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            val handle = invokeOnTimeout(
                timeMillis,
                Runnable {
                    if (continuation.isActive) {
                        with(continuation) { resumeUndispatched(Unit) }
                    }
                },
                continuation.context,
            )
            // Intentionally registers invokeOnCancellation just like Win32UiDispatcher does.
            continuation.invokeOnCancellation { handle.dispose() }
        }

        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
            val item = ScheduledTimeout(timeMillis, block)
            item.onDispose = { disposedTimeoutCount.incrementAndGet() }
            synchronized(scheduledTimeouts) {
                scheduledTimeouts.add(item)
            }
            return item
        }

        fun drainImmediate() {
            while (true) {
                val next = synchronized(immediateQueue) {
                    if (immediateQueue.isEmpty()) null else immediateQueue.removeFirst()
                } ?: break
                next.run()
            }
        }

        fun fireActiveTimeouts() {
            val snapshot = synchronized(scheduledTimeouts) {
                val copy = scheduledTimeouts.toList()
                scheduledTimeouts.clear()
                copy
            }
            for (t in snapshot) {
                if (!t.disposed) {
                    t.block.run()
                }
            }
        }
    }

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
        val fakeUi = object : FakeDelayUiDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatches.incrementAndGet()
                block.run()
            }
        }
        val prev = Win32RuntimeHooks.uiDispatcher
        Win32RuntimeHooks.attachUiDispatcher(fakeUi)
        try {
            val res = withContext(Dispatchers.Main) { 42 }
            assertEquals(42, res)
            assertTrue(dispatches.get() >= 1)
        } finally {
            Win32RuntimeHooks.detachUiDispatcher(prev)
        }
    }

    @Test
    fun `Dispatchers Main preserves strict FIFO order across concurrent work arriving during attach`() {
        val prevDispatcher = Win32RuntimeHooks.uiDispatcher
        val prevIsOnUi = Win32RuntimeHooks.isOnUiThread
        Win32RuntimeHooks.detachUiDispatcher(null)
        Win32RuntimeHooks.isOnUiThread = null
        try {
            val order = CopyOnWriteArrayList<String>()
            val ranThreadId = AtomicLong(-1L)
            val preScope = CoroutineScope(Dispatchers.Main)

            preScope.launch {
                ranThreadId.set(Thread.currentThread().threadId())
                order.add("early-1")
            }
            preScope.launch {
                order.add("early-2")
            }
            assertTrue(order.isEmpty(), "Expected pre-window work to wait for UI dispatcher, got $order")

            val enteredFirstDispatch = CountDownLatch(1)
            val concurrentQueued = CountDownLatch(1)
            val firstDispatchHook = AtomicInteger(0)

            val barrierUi = object : FakeDelayUiDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    super.dispatch(context, block)
                    if (firstDispatchHook.incrementAndGet() == 1) {
                        enteredFirstDispatch.countDown()
                        assertTrue(
                            concurrentQueued.await(5, TimeUnit.SECONDS),
                            "Concurrent dispatcher thread did not enqueue during attach",
                        )
                    }
                }
            }

            val concurrentThread = Thread {
                assertTrue(enteredFirstDispatch.await(5, TimeUnit.SECONDS))
                Dispatchers.Main.dispatch(EmptyCoroutineContext, Runnable { order.add("during-attach") })
                concurrentQueued.countDown()
            }.apply { start() }

            val expectedUiThread = Thread.currentThread().threadId()
            Win32RuntimeHooks.attachUiDispatcher(barrierUi)
            concurrentThread.join(5_000L)
            assertFalse(concurrentThread.isAlive, "Concurrent thread should have finished")

            Dispatchers.Main.dispatch(EmptyCoroutineContext, Runnable { order.add("after-attach") })
            barrierUi.drainImmediate()

            assertEquals(expectedUiThread, ranThreadId.get())
            assertEquals(
                listOf("early-1", "early-2", "during-attach", "after-attach"),
                order.toList(),
                "Concurrent work arriving during attach must never overtake earlier buffered tasks",
            )
            preScope.cancel()
        } finally {
            Win32RuntimeHooks.detachUiDispatcher(prevDispatcher)
            Win32RuntimeHooks.isOnUiThread = prevIsOnUi
        }
    }

    @Test
    fun `pre-window delay handoff uses single cancellation owner across pre-attach and post-attach cancellation`() {
        val prevDispatcher = Win32RuntimeHooks.uiDispatcher
        val prevIsOnUi = Win32RuntimeHooks.isOnUiThread
        Win32RuntimeHooks.detachUiDispatcher(null)
        Win32RuntimeHooks.isOnUiThread = null
        try {
            val delayMain = Dispatchers.Main as Delay
            val directFakeUi = FakeDelayUiDispatcher()
            val transferRan = CopyOnWriteArrayList<String>()
            val disposedTimeoutFired = AtomicInteger(0)
            val unconfinedScope = CoroutineScope(Dispatchers.Unconfined)

            // Suspend three continuations directly on PreWindowMainQueue before attach:
            // 1. Cancelled BEFORE attach (must be unlinked and never transferred)
            // 2. Cancelled AFTER attach (must dispose its delegated UI handle without throwing)
            // 3. Allowed to fire AFTER attach (must resume cleanly on UI dispatcher)
            val preCancelJob = unconfinedScope.launch {
                kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
                    delayMain.scheduleResumeAfterDelay(60_000L, cont)
                }
                transferRan.add("pre-cancelled-suspended")
            }
            val postCancelJob = unconfinedScope.launch {
                kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
                    delayMain.scheduleResumeAfterDelay(60_000L, cont)
                }
                transferRan.add("post-cancelled-suspended")
            }
            val fireJob = unconfinedScope.launch {
                kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
                    delayMain.scheduleResumeAfterDelay(10L, cont)
                }
                transferRan.add("fired-suspended")
            }

            // Enqueue a pre-window invokeOnTimeout and dispose it BEFORE attach to verify unlinking
            val preDisposedTimeout = delayMain.invokeOnTimeout(
                10_000L,
                Runnable { disposedTimeoutFired.incrementAndGet() },
                EmptyCoroutineContext,
            )
            preDisposedTimeout.dispose()

            // Cancel first continuation BEFORE attach
            preCancelJob.cancel()
            assertTrue(preCancelJob.isCancelled)

            // Attach MUST NOT throw IllegalStateException (single invokeOnCancellation owner!)
            Win32RuntimeHooks.attachUiDispatcher(directFakeUi)
            // Only postCancelJob and fireJob should have been transferred (preCancelJob and preDisposedTimeout unlinked)
            assertEquals(2, directFakeUi.scheduledTimeouts.size)

            // Cancel second continuation AFTER attach -> must dispose its delegated handle cleanly
            postCancelJob.cancel()
            assertTrue(postCancelJob.isCancelled)
            assertEquals(1, directFakeUi.disposedTimeoutCount.get())

            // Fire remaining active timeout -> only fireJob resumes!
            directFakeUi.fireActiveTimeouts()
            directFakeUi.drainImmediate()
            assertTrue(fireJob.isCompleted && !fireJob.isCancelled)
            assertEquals(listOf("fired-suspended"), transferRan.toList())
            assertEquals(0, disposedTimeoutFired.get())

            unconfinedScope.cancel()
        } finally {
            Win32RuntimeHooks.detachUiDispatcher(prevDispatcher)
            Win32RuntimeHooks.isOnUiThread = prevIsOnUi
        }
    }

    @Test
    fun `non-Delay dispatcher is rejected cleanly instead of executing delays immediately`() = runBlocking {
        val prevDispatcher = Win32RuntimeHooks.uiDispatcher
        Win32RuntimeHooks.detachUiDispatcher(null)
        try {
            val nonDelay = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    block.run()
                }
            }
            assertFailsWith<IllegalArgumentException> {
                Win32RuntimeHooks.attachUiDispatcher(nonDelay)
            }
            assertNull(Win32RuntimeHooks.uiDispatcher, "Failed attach must not publish non-Delay dispatcher")

            // Even if assigned directly, delay() must reject rather than resume immediately
            Win32RuntimeHooks.uiDispatcher = nonDelay
            assertFailsWith<IllegalStateException> {
                withContext(Dispatchers.Main) {
                    delay(60_000L)
                }
            }
        } finally {
            Win32RuntimeHooks.detachUiDispatcher(prevDispatcher)
        }
    }
}
