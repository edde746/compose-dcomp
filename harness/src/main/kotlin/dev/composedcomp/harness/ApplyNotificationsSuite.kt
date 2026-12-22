package dev.composedcomp.harness

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowPlacementMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A global snapshot write made between frames reaches its observers without a frame, and the UI thread's wakes for those
 * notifications never keep input from the window.
 *
 * The checks measure from a background thread while the UI thread is left alone: polling on the UI thread would wake it
 * and hide a missing wake.
 */
internal val applySuite = listOf(
    HarnessTest("writes between frames reach their observers without a frame", body = ::writesBetweenFrames),
    HarnessTest("real clicks reach the window under a write stream", body = ::clicksUnderWriteStream),
    HarnessTest("the UI thread's wakes with nothing changing", body = ::idleWakes),
)

private const val APPLY_BOUND_MS = 100L
private const val CLICK_BOUND_MS = 250L
private const val CLICKS = 12
private const val SC_MINIMIZE = 0xF020L
private const val SC_RESTORE = 0xF120L

private fun ms(nanos: Long): String = "%.1f".format(nanos / 1_000_000.0)

private class WriteProbe {
    val value = mutableIntStateOf(0)
    val seenAt = ConcurrentHashMap<Int, Long>()
    val presentsAt = ConcurrentHashMap<Int, Long>()

    /** Read in composition only, and when a composition first saw each value. */
    val composed = mutableIntStateOf(0)
    val composedAt = ConcurrentHashMap<Int, Long>()
}

/** Waits up to a second, off the UI thread, for [time] to be recorded. */
private fun awaitTime(time: () -> Long?): Long? {
    val deadline = System.nanoTime() + 1_000_000_000L
    while (System.nanoTime() < deadline) {
        time()?.let { return it }
        Thread.sleep(1L)
    }
    return time()
}

@OptIn(UnsafeNativeHandleApi::class)
private fun writesBetweenFrames() {
    val probe = WriteProbe()
    val placementSeenAt = ConcurrentHashMap<WindowPlacementMode, Long>()
    val problems = mutableListOf<String>()
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp harness")
    fun presents() = state.telemetry.composePresentCount

    fun requireInTime(case: String, latency: Long?) {
        println("  $case: ${latency?.let { "seen after ${ms(it)} ms" } ?: "not seen within 1 s"}")
        if (latency == null || latency > APPLY_BOUND_MS * 1_000_000L) {
            problems += "$case: ${latency?.let { "${ms(it)} ms" } ?: "not seen within 1 s"}"
        }
    }

    fun measure(case: String, v: Int, write: () -> Unit) {
        val framesBefore = presents()
        val writtenAt = System.nanoTime()
        write()
        requireInTime(case, awaitTime { probe.seenAt[v] }?.let { it - writtenAt })
        val frames = (probe.presentsAt[v] ?: presents()) - framesBefore
        if (frames != 0L) problems += "$case: $frames frame(s) presented before it was seen"
    }

    harnessWindow(state = state, content = {
        LaunchedEffect(Unit) {
            snapshotFlow { probe.value.intValue }.collect { v ->
                probe.presentsAt.putIfAbsent(v, presents())
                probe.seenAt.putIfAbsent(v, System.nanoTime())
            }
        }
        LaunchedEffect(Unit) {
            snapshotFlow { windowState.placementMode }.collect { placementSeenAt.putIfAbsent(it, System.nanoTime()) }
        }
        val composed = probe.composed.intValue
        SideEffect { probe.composedAt.putIfAbsent(composed, System.nanoTime()) }
        Box(Modifier.fillMaxSize().background(PanelColor))
    }) {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        val uiThread = Dispatchers.Main.asExecutor()
        withContext(Dispatchers.IO) {
            Thread.sleep(500L)
            measure("visible, from a background thread", 1) { probe.value.intValue = 1 }
            Thread.sleep(200L)
            measure("visible, from a UI thread task", 2) { uiThread.execute { probe.value.intValue = 2 } }

            // Minimize as the title bar's button does.
            if (isWindows) {
                Win32.postMessage(hwnd, Win32.WM_SYSCOMMAND, SC_MINIMIZE, 0L)
                checkNotNull(awaitTime { if (Win32.isIconic(hwnd)) 0L else null }) { "The window did not minimize" }
                val minimizedAt = System.nanoTime()
                // Seen before IsIconic was polled counts as at once.
                requireInTime(
                    "the minimize itself",
                    awaitTime { placementSeenAt[WindowPlacementMode.Minimized] }?.let { maxOf(0L, it - minimizedAt) },
                )
            } else {
                uiThread.execute { state.placementMode = WindowPlacementMode.Minimized }
            }
            // A Wayland window may draw on after the request.
            val quietBy = System.nanoTime() + 5_000_000_000L
            var stable: Long
            do {
                check(System.nanoTime() < quietBy) { "The window still draws 5 s after it was minimized" }
                stable = presents()
                Thread.sleep(400L)
            } while (presents() != stable)

            measure("minimized, from a background thread", 3) { probe.value.intValue = 3 }
            Thread.sleep(200L)
            measure("minimized, from a UI thread task", 4) { uiThread.execute { probe.value.intValue = 4 } }

            // Compose recomposes only in frames, so a minimized window may see this write after it is restored.
            probe.composed.intValue = 1
            Thread.sleep(500L)
            val whileMinimized = probe.composedAt.containsKey(1)
            if (isWindows) {
                Win32.postMessage(hwnd, Win32.WM_SYSCOMMAND, SC_RESTORE, 0L)
            } else {
                uiThread.execute { state.placementMode = WindowPlacementMode.Normal }
            }
            val composed = awaitTime { probe.composedAt[1] } != null
            println("  composition saw a write made while minimized: ${if (whileMinimized) "while minimized" else "after the restore"}")
            if (!composed) problems += "composition never saw a write made while minimized"
        }
    }
    check(problems.isEmpty()) { problems.joinToString("; ") }
}

private fun clicksUnderWriteStream() {
    // On Wayland the wake is an eventfd beside the display's fd, and every poll dispatches all of the display's events.
    windowsOnly()
    val problems = listOf(
        clickLatencies("animation", appObserver = false, backgroundWrites = false),
        clickLatencies("animation, app observer", appObserver = true, backgroundWrites = false),
        clickLatencies("animation, app observer, background writes", appObserver = true, backgroundWrites = true),
    ).filterNotNull()
    check(problems.isEmpty()) { problems.joinToString("; ") }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun clickLatencies(variant: String, appObserver: Boolean, backgroundWrites: Boolean): String? {
    val lastPress = AtomicLong(0L)
    val backgroundState = mutableIntStateOf(0)
    var problem: String? = null
    // An app's own pump next to the host's: a coalesced sendApplyNotifications() after each write.
    val notifying = AtomicBoolean(false)
    val main = Dispatchers.Main.asExecutor()
    val observer = if (appObserver) {
        Snapshot.registerGlobalWriteObserver {
            if (notifying.compareAndSet(false, true)) {
                main.execute {
                    notifying.set(false)
                    Snapshot.sendApplyNotifications()
                }
            }
        }
    } else {
        null
    }
    try {
        harnessWindow(
            state = DirectCompositionWindowState(initialTitle = "compose-dcomp harness", initialAlwaysOnTop = true),
            content = {
                val phase by rememberInfiniteTransition().animateFloat(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse),
                )
                Box(
                    Modifier.fillMaxSize()
                        .drawBehind { drawRect(Color(red = phase, green = 0.3f, blue = 1f - phase)) }
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    if (awaitPointerEvent().type == PointerEventType.Press) lastPress.set(System.nanoTime())
                                }
                            }
                        },
                )
            },
        ) {
            awaitShown()
            windowState.bringToFront()
            val hwnd = nativeSurfaceHandle
            val client = getClientRectScreenPx()
            val centerX = (client[0] + client[2]) / 2
            val centerY = (client[1] + client[3]) / 2
            withContext(Dispatchers.IO) {
                Thread.sleep(600L)
                val framesBefore = windowState.telemetry.composePresentCount
                val start = System.nanoTime()
                val writer = if (backgroundWrites) startWriter { backgroundState.intValue++ } else null
                val originalCursor = Win32.cursorPos()
                val sentAt = mutableListOf<Long>()
                val latencies = mutableListOf<Long?>()
                MessageTrace.start(Win32.windowThreadId(hwnd))
                try {
                    repeat(CLICKS) { i ->
                        val x = centerX + (i % 5) * 7 - 14
                        val y = centerY + (i % 3) * 7 - 7
                        Win32.setCursorPos(x, y)
                        Thread.sleep(40L)
                        // A real click goes to whatever is there, which must never be another application.
                        check(Win32.windowAt(x, y) == hwnd) { "Another window covers the harness window" }
                        val t0 = System.nanoTime()
                        Win32.sendLeftClick()
                        val deadline = t0 + 1_500_000_000L
                        while (lastPress.get() < t0 && System.nanoTime() < deadline) Thread.sleep(1L)
                        sentAt += t0
                        latencies += lastPress.get().takeIf { it >= t0 }?.let { it - t0 }
                        Thread.sleep(120L)
                    }
                } finally {
                    MessageTrace.stop()
                    writer?.stopAndJoin()
                    Win32.setCursorPos(originalCursor.first, originalCursor.second)
                }
                val fps = (windowState.telemetry.composePresentCount - framesBefore) * 1e9 / (System.nanoTime() - start)
                println("  $variant: latencies ms ${latencies.joinToString { it?.let(::ms) ?: "missing" }}; %.1f fps".format(fps))
                val late = latencies.count { it == null || it > CLICK_BOUND_MS * 1_000_000L }
                if (late > 0) {
                    problem = "$variant: $late of $CLICKS clicks missing or later than $CLICK_BOUND_MS ms"
                    MessageTrace.report(sentAt).forEach { println("    $it") }
                }
            }
        }
    } finally {
        observer?.dispose()
    }
    return problem
}

private fun startWriter(write: () -> Unit): Thread = thread(isDaemon = true, name = "apply-writer") {
    try {
        while (true) {
            write()
            Thread.sleep(2L)
        }
    } catch (_: InterruptedException) {
        // stopAndJoin()
    }
}

private fun idleWakes() {
    for (appTimer in listOf(false, true)) {
        harnessWindow(content = {
            if (appTimer) {
                LaunchedEffect(Unit) {
                    while (true) {
                        delay(250L)
                        Snapshot.sendApplyNotifications()
                    }
                }
            }
            Box(Modifier.fillMaxSize().background(PanelColor))
        }) {
            awaitShown()
            val threadId = currentUiThreadId()
            withContext(Dispatchers.IO) {
                Thread.sleep(1_000L)
                val framesBefore = windowState.telemetry.composePresentCount
                val before = contextSwitches(threadId)
                val start = System.nanoTime()
                Thread.sleep(5_000L)
                val wakes = (contextSwitches(threadId) - before) * 1e9 / (System.nanoTime() - start)
                val frames = windowState.telemetry.composePresentCount - framesBefore
                println("  ${if (appTimer) "with an app's 250 ms timer" else "idle"}: %.1f UI thread wakes/s, $frames frames".format(wakes))
                check(frames == 0L) { "$frames frames drawn with nothing changing" }
            }
        }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun DirectCompositionWindowScope.currentUiThreadId(): Long =
    if (isWindows) {
        Win32.windowThreadId(nativeSurfaceHandle).toLong()
    } else {
        Files.readSymbolicLink(Path.of("/proc/thread-self")).fileName.toString().toLong()
    }

/** The thread's context switches so far: each is a wait it left, or a rare preemption. */
private fun contextSwitches(threadId: Long): Long {
    if (isWindows) return Win32.threadContextSwitches(threadId.toInt())
    val status = Files.readAllLines(Path.of("/proc/self/task/$threadId/status"))
    fun field(name: String) = status.first { it.startsWith("$name:") }.substringAfter(':').trim().toLong()
    return field("voluntary_ctxt_switches") + field("nonvoluntary_ctxt_switches")
}

/**
 * A `WH_GETMESSAGE` hook on the UI thread: each message it retrieves, with the time and the kinds of messages still
 * queued then. It explains a late click.
 */
private object MessageTrace {
    private const val CAPACITY = 1 shl 18
    private const val WAKE = 0x8001 // WM_APP + 1
    private const val QS_MOUSEBUTTON = 0x0004
    private val times = LongArray(CAPACITY)
    private val messages = IntArray(CAPACITY)
    private val queued = IntArray(CAPACITY)

    @Volatile
    private var count = 0
    private var hook = 0L

    private val setHook =
        Win32.user32("SetWindowsHookExW", ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
    private val callNext =
        Win32.user32("CallNextHookEx", ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG)
    private val unhook = Win32.user32("UnhookWindowsHookEx", ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
    private val getQueueStatus = Win32.user32("GetQueueStatus", ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)

    private val stub: MemorySegment = Linker.nativeLinker().upcallStub(
        MethodHandles.lookup().findStatic(
            MessageTrace::class.java,
            "onMessage",
            MethodType.methodType(Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType),
        ),
        FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
        Arena.global(),
    )

    @JvmStatic
    fun onMessage(code: Int, wParam: Long, lParam: Long): Long {
        val n = count
        if (code >= 0 && wParam == 1L /* PM_REMOVE */ && n < CAPACITY) {
            times[n] = System.nanoTime()
            messages[n] = MemorySegment.ofAddress(lParam).reinterpret(48L).get(ValueLayout.JAVA_INT, 8L)
            queued[n] = (getQueueStatus.invokeExact(0x04FF /* QS_ALLINPUT */) as Int) ushr 16
            count = n + 1
        }
        return callNext.invokeExact(0L, code, wParam, lParam) as Long
    }

    fun start(threadId: Int) {
        count = 0
        hook = setHook.invokeExact(3 /* WH_GETMESSAGE */, stub, 0L, threadId) as Long
        check(hook != 0L) { "SetWindowsHookExW failed" }
    }

    fun stop() {
        val removed = unhook.invokeExact(hook) as Int
        check(removed != 0) { "UnhookWindowsHookEx failed" }
    }

    /** Per click, what the UI thread retrieved between `SendInput` and the click's `WM_LBUTTONDOWN`. */
    fun report(sentAt: List<Long>): List<String> {
        val n = count
        return sentAt.mapIndexed { click, t0 ->
            val from = (0 until n).firstOrNull { times[it] >= t0 } ?: n
            val down = (from until n).firstOrNull { messages[it] == Win32.WM_LBUTTONDOWN }
            if (down == null) {
                "click ${click + 1}: WM_LBUTTONDOWN was never retrieved"
            } else {
                val overtaking = (from until down).count { messages[it] == WAKE && queued[it] and QS_MOUSEBUTTON != 0 }
                "click ${click + 1}: WM_LBUTTONDOWN retrieved after ${ms(times[down] - t0)} ms and ${down - from} messages, " +
                    "$overtaking of them wakes taken while a mouse button message was queued"
            }
        }
    }
}
