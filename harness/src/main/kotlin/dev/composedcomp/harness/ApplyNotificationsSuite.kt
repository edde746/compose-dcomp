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
import androidx.compose.runtime.DisposableEffect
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
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * `apply`: a global snapshot write made between frames reaches its observers without a frame, and the UI thread's wakes
 * for those notifications never keep input from the window. The host sends them through the `GlobalSnapshotManager`
 * registration of its `FrameRecomposer` (DESIGN.md, the frame loop): a coalesced `Snapshot.sendApplyNotifications()`
 * on the UI thread after global writes, frame or not.
 *
 * - APPLY-1: writes while the window draws nothing (visible and idle, then minimized: from another thread, from a task
 *   on the UI thread, and the minimize itself) reach a `snapshotFlow` within [APPLY_BOUND_MS], with no frame presented
 *   in between. It also reports when composition sees a write made while minimized: at the next frame, as Compose
 *   recomposes only in frames.
 * - APPLY-2 (Windows): real `SendInput` clicks reach the window within [CLICK_BOUND_MS] while an infinite animation writes
 *   state every frame, an app's own write observer posts a coalesced `sendApplyNotifications()` to the UI thread after
 *   each write (a second pump next to the host's) and another thread writes state every 2 ms. A `WH_GETMESSAGE` hook
 *   traces the order in which the UI thread retrieves its messages, and whether a mouse button message was queued
 *   while it took a wake.
 * - APPLY-3: the UI thread's wakes per second (its context switches) with nothing changing, and with an app's 250 ms
 *   `sendApplyNotifications()` timer.
 *
 * [which] is `apply` for all three, or `apply-1`, `apply-2`, `apply-3` for one.
 */
internal fun runApplyNotificationsSuite(which: String = "apply") {
    val isLinux = System.getProperty("os.name", "").lowercase(java.util.Locale.ROOT).contains("linux")
    val failures = ArrayList<String>()
    if (which == "apply" || which == "apply-1") runApply1WritesBetweenFrames(isLinux)?.let(failures::add)
    if (which == "apply" || which == "apply-2") {
        if (isLinux) println("[APPLY-2] Windows only: on Wayland the wake is an eventfd beside the display's fd, and every poll reads and dispatches all of the display's events") else runApply2ClicksUnderWriteStream()?.let(failures::add)
    }
    if (which == "apply" || which == "apply-3") runApply3IdleWakes(isLinux)
    check(failures.isEmpty()) { "apply suite failed:\n" + failures.joinToString("\n") }
}

private const val APPLY_BOUND_MS = 100L
private const val CLICK_BOUND_MS = 250L

private fun ms(nanos: Long): String = "%.1f".format(nanos / 1_000_000.0)

/**
 * One window for a check: [driver] runs on a thread of its own once the first frame is presented, then the window
 * closes. Fails when the window closes before the driver has ended, or the driver doesn't end within 5 s of the close
 * it asked for.
 */
@OptIn(UnsafeNativeHandleApi::class)
private fun runWindowWithDriver(
    title: String,
    presents: AtomicLong,
    content: @androidx.compose.runtime.Composable DirectCompositionWindowScope.() -> Unit,
    driver: (DirectCompositionWindowScope) -> Unit,
) {
    val state = DirectCompositionWindowState(initialTitle = title)
    val scopeRef = AtomicReference<DirectCompositionWindowScope?>(null)
    val failure = AtomicReference<Throwable?>(null)
    // Set before the driver asks the window to close: a window that closed while it is still false closed early.
    val driverEnded = AtomicBoolean(false)
    // Whether the window closed, or was asked to by anyone but the driver, before the driver had ended: recorded then,
    // not after the teardown, during which the driver may still end.
    val closedEarly = AtomicBoolean(false)
    val driverThread = Thread({
        try {
            val shown = System.nanoTime() + 10_000_000_000L
            while (presents.get() < 1L) {
                check(System.nanoTime() < shown) { "the window presented no frame within 10 s" }
                Thread.sleep(10L)
            }
            driver(scopeRef.get() ?: error("no window scope"))
        } catch (t: Throwable) {
            failure.set(t)
        } finally {
            driverEnded.set(true)
            scopeRef.get()?.let { s -> s.runOnUiThread { s.windowState.close() } }
        }
    }, "apply-driver").apply { isDaemon = true }
    runDirectCompositionWindow(
        state = state,
        config = DirectCompositionConfig(
            title = title,
            widthDp = 640,
            heightDp = 420,
            x = 120,
            y = 120,
            alwaysOnTop = true,
            vsync = true,
        ),
        onFramePresented = { presents.set(it.composePresentCount) },
        onCloseRequest = {
            if (!driverEnded.get()) closedEarly.set(true)
            state.close()
        },
        onReady = { scope ->
            scopeRef.set(scope)
            driverThread.start()
        },
        content = {
            DisposableEffect(Unit) { onDispose { if (!driverEnded.get()) closedEarly.set(true) } }
            content()
        },
    )
    if (closedEarly.get() || !driverEnded.get()) {
        driverThread.interrupt()
        error("the window closed before the check's driver had ended" + (failure.get()?.let { " (the driver failed: ${it.message ?: it})" } ?: ""))
    }
    driverThread.join(5_000L)
    check(!driverThread.isAlive) { "the check's driver didn't end within 5 s of closing the window" }
    failure.get()?.let { throw it }
}

private class WriteProbe {
    val value = mutableIntStateOf(0)
    val seenAt = ConcurrentHashMap<Int, Long>()
    val presentsAt = ConcurrentHashMap<Int, Long>()
    /** Read in composition only: when a composition first saw each value. */
    val composed = mutableIntStateOf(0)
    val composedAt = ConcurrentHashMap<Int, Long>()

    /** Waits up to a second for the collector to see [v]; the latency from [writtenAt], or null. */
    fun awaitSeen(v: Int, writtenAt: Long): Long? {
        val deadline = writtenAt + 1_000_000_000L
        while (System.nanoTime() < deadline) {
            seenAt[v]?.let { return it - writtenAt }
            Thread.sleep(1L)
        }
        return seenAt[v]?.let { it - writtenAt }
    }
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runApply1WritesBetweenFrames(isLinux: Boolean): String? {
    println("[APPLY-1] A global write while the window draws no frames reaches a snapshotFlow within ${APPLY_BOUND_MS} ms, without a frame...")
    val presents = AtomicLong(0L)
    val probe = WriteProbe()
    val placementSeenAt = ConcurrentHashMap<WindowPlacementMode, Long>()
    val lines = ArrayList<String>()
    val problems = ArrayList<String>()

    fun measure(case: String, v: Int, write: () -> Unit) {
        val framesBefore = presents.get()
        val t0 = System.nanoTime()
        write()
        val latency = probe.awaitSeen(v, t0)
        val frames = (probe.presentsAt[v] ?: presents.get()) - framesBefore
        val line = "case=$case seen=${latency != null} latencyMs=${latency?.let(::ms) ?: "none(>1000)"} framesBetween=$frames"
        lines += line
        println("[APPLY-1] $line")
        if (latency == null || latency > APPLY_BOUND_MS * 1_000_000L) problems += "$case: ${latency?.let { "${ms(it)} ms" } ?: "not seen within 1 s"}"
        if (frames != 0L) problems += "$case: $frames frame(s) presented before it was seen"
    }

    runWindowWithDriver(
        title = "compose-dcomp APPLY-1",
        presents = presents,
        content = {
            LaunchedEffect(Unit) {
                snapshotFlow { probe.value.intValue }.collect { v ->
                    probe.seenAt.putIfAbsent(v, System.nanoTime())
                    probe.presentsAt.putIfAbsent(v, presents.get())
                }
            }
            LaunchedEffect(Unit) {
                snapshotFlow { windowState.placementMode }.collect { m -> placementSeenAt.putIfAbsent(m, System.nanoTime()) }
            }
            val composed = probe.composed.intValue
            SideEffect { probe.composedAt.putIfAbsent(composed, System.nanoTime()) }
            Box(Modifier.fillMaxSize().background(Color(0xFF203040)))
        },
        driver = { scope ->
            Thread.sleep(500L)
            measure("visible-idle/background-thread", 1) { probe.value.intValue = 1 }
            Thread.sleep(200L)
            measure("visible-idle/ui-thread-task", 2) { Dispatchers.Main.asExecutor().execute { probe.value.intValue = 2 } }

            // Minimize as the title bar's button does, then wait until no frames are drawn.
            val minimizedAt: Long
            if (isLinux) {
                scope.runOnUiThread { scope.windowState.placementMode = WindowPlacementMode.Minimized }
                minimizedAt = System.nanoTime()
            } else {
                Win32TestBridge.postMessage(scope.hwnd, WM_SYSCOMMAND, SC_MINIMIZE, 0L)
                val until = System.nanoTime() + 2_000_000_000L
                while (!Win32TestBridge.isIconic(scope.hwnd) && System.nanoTime() < until) Thread.sleep(1L)
                check(Win32TestBridge.isIconic(scope.hwnd)) { "the window didn't minimize" }
                minimizedAt = System.nanoTime()
            }
            val placementLatency = run {
                val deadline = minimizedAt + 1_000_000_000L
                while (placementSeenAt[WindowPlacementMode.Minimized] == null && System.nanoTime() < deadline) Thread.sleep(1L)
                placementSeenAt[WindowPlacementMode.Minimized]?.let { it - minimizedAt }
            }
            val from = if (isLinux) "from the request: a Wayland window isn't told it's minimized" else "from IsIconic"
            val placementLine = "case=minimize/placementMode seen=${placementLatency != null} latencyMs=${placementLatency?.let(::ms) ?: "none(>1000)"} ($from)"
            lines += placementLine
            println("[APPLY-1] $placementLine")
            if (!isLinux && (placementLatency == null || placementLatency > APPLY_BOUND_MS * 1_000_000L)) {
                problems += "minimize/placementMode: ${placementLatency?.let { "${ms(it)} ms" } ?: "not seen within 1 s"}"
            }
            // Up to 5 s for 400 ms without a frame: a minimized window may draw on (Wayland doesn't promise it stops).
            val quietBy = System.nanoTime() + 5_000_000_000L
            var stable = presents.get()
            Thread.sleep(400L)
            while (presents.get() != stable) {
                check(System.nanoTime() < quietBy) { "the window still presented frames 5 s after it was minimized (${presents.get() - stable} in the last 400 ms): no write can be measured between frames" }
                stable = presents.get()
                Thread.sleep(400L)
            }
            measure("minimized/background-thread", 3) { probe.value.intValue = 3 }
            Thread.sleep(200L)
            measure("minimized/ui-thread-task", 4) { Dispatchers.Main.asExecutor().execute { probe.value.intValue = 4 } }

            // Composition reads: the write's apply notification invalidates the composition, which recomposes in a frame.
            val composedWrittenAt = System.nanoTime()
            probe.composed.intValue = 1
            Thread.sleep(500L)
            val composedMinimized = probe.composedAt[1]
            val restoreAt = System.nanoTime()
            if (isLinux) {
                scope.runOnUiThread { scope.windowState.placementMode = WindowPlacementMode.Normal }
            } else {
                Win32TestBridge.postMessage(scope.hwnd, WM_SYSCOMMAND, SC_RESTORE, 0L)
            }
            Thread.sleep(500L)
            val info = "info: composition saw a write made while minimized " + when {
                composedMinimized != null -> "after ${ms(composedMinimized - composedWrittenAt)} ms, minimized"
                probe.composedAt[1] != null -> "only at the restore's frame, ${ms(probe.composedAt[1]!! - restoreAt)} ms after the restore (no frames while minimized)"
                else -> "not even after the restore"
            }
            lines += info
            println("[APPLY-1] $info")
        },
    )
    println("RESULT_APPLY1 " + if (problems.isEmpty()) "PASS" else "FAIL: " + problems.joinToString("; "))
    return if (problems.isEmpty()) null else "APPLY-1: " + problems.joinToString("; ")
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runApply2ClicksUnderWriteStream(): String? {
    println("[APPLY-2] Real SendInput clicks reach the window within ${CLICK_BOUND_MS} ms while an infinite animation writes state every frame and a write observer posts apply notifications to the UI thread...")
    val problems = ArrayList<String>()
    for (variant in listOf("animation", "animation+app-observer", "animation+app-observer+background-writes")) {
        val presents = AtomicLong(0L)
        val presses = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val pressCount = AtomicLong(0L)
        val stopWriter = AtomicBoolean(false)
        val bgState = mutableIntStateOf(0)
        val notifying = AtomicBoolean(false)
        val observer = if (variant.contains("app-observer")) {
            val main = Dispatchers.Main.asExecutor()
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
        val result = StringBuilder()
        try {
            runWindowWithDriver(
                title = "compose-dcomp APPLY-2",
                presents = presents,
                content = {
                    val transition = rememberInfiniteTransition()
                    val phase by transition.animateFloat(
                        initialValue = 0f,
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse),
                    )
                    Box(
                        Modifier
                            .fillMaxSize()
                            .drawBehind { drawRect(Color(red = phase, green = 0.3f, blue = 1f - phase)) }
                            .pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val e = awaitPointerEvent()
                                        if (e.type == PointerEventType.Press) {
                                            presses.add(System.nanoTime())
                                            pressCount.incrementAndGet()
                                        }
                                    }
                                }
                            },
                    )
                },
                driver = { scope ->
                    val hwnd = scope.hwnd
                    Win32TestBridge.setForeground(hwnd)
                    Thread.sleep(600L)
                    val writer = if (variant.contains("background-writes")) {
                        Thread({
                            var i = 0
                            while (!stopWriter.get()) {
                                bgState.intValue = ++i
                                Thread.sleep(2L)
                            }
                        }, "apply-writer").apply { isDaemon = true; start() }
                    } else {
                        null
                    }
                    val (cx, cy) = Win32Input.windowCenter(hwnd)
                    val uiTid = Win32Input.windowThreadId(hwnd)
                    val framesStart = presents.get()
                    val tStart = System.nanoTime()
                    MessageTrace.start(uiTid)
                    val latencies = ArrayList<Long?>()
                    val sendTimes = ArrayList<Long>()
                    try {
                        repeat(CLICKS) { i ->
                            val before = pressCount.get()
                            Win32Input.setCursorPos(cx + (i % 5) * 7 - 14, cy + (i % 3) * 7 - 7)
                            Thread.sleep(40L)
                            val t0 = System.nanoTime()
                            sendTimes += t0
                            // The press and release in one SendInput, as a test harness's click (and a quick user's) is.
                            Win32Input.sendLeftClick()
                            val deadline = t0 + 1_500_000_000L
                            while (pressCount.get() == before && System.nanoTime() < deadline) Thread.sleep(1L)
                            latencies += if (pressCount.get() > before) presses.last() - t0 else null
                            Thread.sleep(120L)
                        }
                    } finally {
                        MessageTrace.stop()
                        stopWriter.set(true)
                        writer?.join(1000L)
                    }
                    val seconds = (System.nanoTime() - tStart) / 1e9
                    val fps = (presents.get() - framesStart) / seconds
                    val got = latencies.count { it != null }
                    val worst = latencies.filterNotNull().maxOrNull()
                    val late = latencies.count { it == null || it > CLICK_BOUND_MS * 1_000_000L }
                    result.append(
                        "variant=$variant presses=$got/$CLICKS late(>${CLICK_BOUND_MS}ms or missing)=$late " +
                            "worstMs=${worst?.let(::ms) ?: "-"} medianMs=${latencies.filterNotNull().sorted().let { if (it.isEmpty()) "-" else ms(it[it.size / 2]) }} " +
                            "fps=${"%.1f".format(fps)}",
                    )
                    println("[APPLY-2] $result")
                    println("[APPLY-2] latenciesMs=" + latencies.joinToString(",") { it?.let(::ms) ?: "x" })
                    MessageTrace.report(sendTimes, seconds).forEach { println("[APPLY-2]   $it") }
                    if (late > 0) problems += "$variant: $late of $CLICKS clicks missing or later than ${CLICK_BOUND_MS} ms (worst ${worst?.let(::ms) ?: "-"} ms)"
                },
            )
        } finally {
            observer?.dispose()
        }
    }
    println("RESULT_APPLY2 " + if (problems.isEmpty()) "PASS" else "FAIL: " + problems.joinToString("; "))
    return if (problems.isEmpty()) null else "APPLY-2: " + problems.joinToString("; ")
}

private const val CLICKS = 12

@OptIn(UnsafeNativeHandleApi::class)
private fun runApply3IdleWakes(isLinux: Boolean) {
    println("[APPLY-3] The UI thread's wakes per second with nothing changing...")
    for (appTimer in listOf(false, true)) runApply3IdleWakes(isLinux, appTimer)
}

@OptIn(UnsafeNativeHandleApi::class)
private fun runApply3IdleWakes(isLinux: Boolean, appTimer: Boolean) {
    val variant = if (appTimer) "idle+app-250ms-apply-timer" else "idle"
    val presents = AtomicLong(0L)
    runWindowWithDriver(
        title = "compose-dcomp APPLY-3",
        presents = presents,
        content = {
            if (appTimer) {
                // An app's own pump: what Tortuga's AppWindow does today.
                LaunchedEffect(Unit) {
                    while (true) {
                        kotlinx.coroutines.delay(250L)
                        Snapshot.sendApplyNotifications()
                    }
                }
            }
            Box(Modifier.fillMaxSize().background(Color(0xFF304020)))
        },
        driver = { scope ->
            val tid = if (isLinux) {
                val latch = CountDownLatch(1)
                val ref = AtomicReference<String>()
                scope.runOnUiThread {
                    ref.set(Files.readSymbolicLink(Path.of("/proc/thread-self")).toString().substringAfterLast('/'))
                    latch.countDown()
                }
                latch.await(2, TimeUnit.SECONDS)
                ref.get().toLong()
            } else {
                Win32Input.windowThreadId(scope.hwnd).toLong()
            }
            Thread.sleep(1_000L)
            val framesBefore = presents.get()
            val c0 = contextSwitches(isLinux, tid)
            val t0 = System.nanoTime()
            Thread.sleep(5_000L)
            val c1 = contextSwitches(isLinux, tid)
            val seconds = (System.nanoTime() - t0) / 1e9
            val frames = presents.get() - framesBefore
            println("[APPLY-3] $variant: ${c1 - c0} context switches of the UI thread in ${"%.2f".format(seconds)} s = ${"%.1f".format((c1 - c0) / seconds)} wakes/s, frames=$frames")
            println("RESULT_APPLY3 variant=$variant wakesPerSecond=${"%.1f".format((c1 - c0) / seconds)} frames=$frames")
        },
    )
}

/** The thread's context switches so far: each one a wait it left (and the rare preemption). */
private fun contextSwitches(isLinux: Boolean, tid: Long): Long {
    if (isLinux) {
        val status = Files.readAllLines(Path.of("/proc/self/task/$tid/status"))
        fun field(name: String) = status.first { it.startsWith("$name:") }.substringAfter(':').trim().toLong()
        return field("voluntary_ctxt_switches") + field("nonvoluntary_ctxt_switches")
    }
    return Win32Input.threadContextSwitches(tid.toInt())
}

private const val WM_SYSCOMMAND = 0x0112
private const val SC_MINIMIZE = 0xF020L
private const val SC_RESTORE = 0xF120L

/** user32/ntdll calls for real input and the UI thread's message trace (no AWT). */
internal object Win32Input {
    private val linker = Linker.nativeLinker()
    private val user32 by lazy { SymbolLookup.libraryLookup("user32.dll", Arena.global()) }
    private val ntdll by lazy { SymbolLookup.libraryLookup("ntdll.dll", Arena.global()) }
    private val kernel32 by lazy { SymbolLookup.libraryLookup("kernel32.dll", Arena.global()) }

    private fun user32(name: String, fd: FunctionDescriptor) = linker.downcallHandle(user32.find(name).orElseThrow(), fd)

    private val mhSetCursorPos by lazy { user32("SetCursorPos", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)) }
    private val mhSendInput by lazy { user32("SendInput", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)) }
    private val mhGetWindowRect by lazy { user32("GetWindowRect", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)) }
    private val mhGetWindowThreadProcessId by lazy { user32("GetWindowThreadProcessId", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)) }
    val mhSetWindowsHookExW by lazy { user32("SetWindowsHookExW", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)) }
    val mhCallNextHookEx by lazy { user32("CallNextHookEx", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG)) }
    val mhUnhookWindowsHookEx by lazy { user32("UnhookWindowsHookEx", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)) }
    val mhGetQueueStatus by lazy { user32("GetQueueStatus", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)) }
    private val mhNtQuerySystemInformation by lazy {
        linker.downcallHandle(
            ntdll.find("NtQuerySystemInformation").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
        )
    }
    private val mhGetCurrentProcessId by lazy {
        linker.downcallHandle(kernel32.find("GetCurrentProcessId").orElseThrow(), FunctionDescriptor.of(ValueLayout.JAVA_INT))
    }

    fun setCursorPos(x: Int, y: Int) {
        check((mhSetCursorPos.invokeExact(x, y) as Int) != 0) { "SetCursorPos failed" }
    }

    /** A left press and release at the cursor, in one `SendInput`. */
    fun sendLeftClick() = Arena.ofConfined().use { arena ->
        // INPUT { DWORD type; MOUSEINPUT mi { LONG dx, dy; DWORD mouseData, dwFlags, time; ULONG_PTR dwExtraInfo } }: 40 bytes.
        val inputs = arena.allocate(80L, 8L)
        inputs.set(ValueLayout.JAVA_INT, 0L, 0) // INPUT_MOUSE
        inputs.set(ValueLayout.JAVA_INT, 20L, 0x0002) // MOUSEEVENTF_LEFTDOWN
        inputs.set(ValueLayout.JAVA_INT, 40L, 0)
        inputs.set(ValueLayout.JAVA_INT, 60L, 0x0004) // MOUSEEVENTF_LEFTUP
        check((mhSendInput.invokeExact(2, inputs, 40) as Int) == 2) { "SendInput failed" }
    }

    fun windowCenter(hwnd: Long): Pair<Int, Int> = Arena.ofConfined().use { arena ->
        val r = arena.allocate(16L)
        check((mhGetWindowRect.invokeExact(hwnd, r) as Int) != 0) { "GetWindowRect failed" }
        val l = r.get(ValueLayout.JAVA_INT, 0L)
        val t = r.get(ValueLayout.JAVA_INT, 4L)
        val rr = r.get(ValueLayout.JAVA_INT, 8L)
        val b = r.get(ValueLayout.JAVA_INT, 12L)
        (l + rr) / 2 to (t + b) / 2 + 12
    }

    fun windowThreadId(hwnd: Long): Int = mhGetWindowThreadProcessId.invokeExact(hwnd, MemorySegment.NULL) as Int

    /** The thread's context switch count, from NtQuerySystemInformation(SystemProcessInformation). */
    fun threadContextSwitches(tid: Int): Long = Arena.ofConfined().use { arena ->
        val pid = (mhGetCurrentProcessId.invokeExact() as Int).toLong()
        var size = 1 shl 20
        var buf: MemorySegment
        val needed = arena.allocate(ValueLayout.JAVA_INT)
        while (true) {
            buf = arena.allocate(size.toLong(), 16L)
            val status = mhNtQuerySystemInformation.invokeExact(5, buf, size, needed) as Int
            if (status == 0xC0000004.toInt()) {
                size = maxOf(size * 2, needed.get(ValueLayout.JAVA_INT, 0L) + 65536)
                continue
            }
            check(status == 0) { "NtQuerySystemInformation failed: 0x${Integer.toHexString(status)}" }
            break
        }
        var off = 0L
        while (true) {
            val next = buf.get(ValueLayout.JAVA_INT, off).toLong() and 0xFFFFFFFFL
            val threads = buf.get(ValueLayout.JAVA_INT, off + 4L)
            val procId = buf.get(ValueLayout.JAVA_LONG, off + 0x50L)
            if (procId == pid) {
                for (i in 0 until threads) {
                    val t = off + 0x100L + i * 0x50L
                    if (buf.get(ValueLayout.JAVA_LONG, t + 0x30L) == tid.toLong()) {
                        return buf.get(ValueLayout.JAVA_INT, t + 0x40L).toLong() and 0xFFFFFFFFL
                    }
                }
                error("thread $tid not found in process $pid")
            }
            if (next == 0L) error("process $pid not found")
            off += next
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }
}

/**
 * A `WH_GETMESSAGE` hook on the UI thread: each message it retrieves (PM_REMOVE), with the time and the kinds of
 * messages still in its queue then (`GetQueueStatus`'s high word).
 */
internal object MessageTrace {
    private const val CAP = 1 shl 18
    private val times = LongArray(CAP)
    private val msgs = IntArray(CAP)
    private val queued = IntArray(CAP)
    @Volatile private var count = 0
    private var hook = 0L
    private val stub: MemorySegment by lazy {
        val mh = MethodHandles.lookup().findStatic(
            MessageTrace::class.java,
            "proc",
            MethodType.methodType(Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType),
        )
        Linker.nativeLinker().upcallStub(
            mh,
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
            Arena.global(),
        )
    }

    @JvmStatic
    fun proc(code: Int, wParam: Long, lParam: Long): Long {
        try {
            if (code >= 0 && wParam == 1L /* PM_REMOVE */) {
                val n = count
                if (n < CAP) {
                    times[n] = System.nanoTime()
                    msgs[n] = MemorySegment.ofAddress(lParam).reinterpret(48L).get(ValueLayout.JAVA_INT, 8L)
                    queued[n] = (Win32Input.mhGetQueueStatus.invokeExact(0x04FF) as Int) ushr 16
                    count = n + 1
                }
            }
        } catch (_: Throwable) {
        }
        return try {
            Win32Input.mhCallNextHookEx.invokeExact(0L, code, wParam, lParam) as Long
        } catch (_: Throwable) {
            0L
        }
    }

    fun start(threadId: Int) {
        count = 0
        hook = Win32Input.mhSetWindowsHookExW.invokeExact(3 /* WH_GETMESSAGE */, stub, 0L, threadId) as Long
        check(hook != 0L) { "SetWindowsHookExW failed" }
    }

    fun stop() {
        if (hook != 0L) {
            Win32Input.mhUnhookWindowsHookEx.invokeExact(hook) as Int
            hook = 0L
        }
    }

    private fun name(m: Int): String = when (m) {
        0x8001 -> "WAKE(WM_APP+1)"
        0x0201 -> "WM_LBUTTONDOWN"
        0x0202 -> "WM_LBUTTONUP"
        0x0200 -> "WM_MOUSEMOVE"
        0x0113 -> "WM_TIMER"
        0x000F -> "WM_PAINT"
        0x0020 -> "WM_SETCURSOR"
        0x0084 -> "WM_NCHITTEST"
        else -> "0x" + Integer.toHexString(m)
    }

    /** Per click: what the UI thread retrieved between SendInput and its WM_LBUTTONDOWN, and the message mix. */
    fun report(sendTimes: List<Long>, seconds: Double): List<String> {
        val n = count
        val out = ArrayList<String>()
        val mix = HashMap<Int, Int>()
        for (i in 0 until n) mix.merge(msgs[i], 1, Int::plus)
        out += "trace: $n messages retrieved in ${"%.2f".format(seconds)} s: " +
            mix.entries.sortedByDescending { it.value }.take(8).joinToString(", ") { "${name(it.key)}=${it.value}" }
        for ((k, t0) in sendTimes.withIndex()) {
            var down = -1
            for (i in 0 until n) if (times[i] >= t0 && msgs[i] == 0x0201) { down = i; break }
            if (down < 0) {
                out += "click ${k + 1}: no WM_LBUTTONDOWN retrieved"
                continue
            }
            var before = 0
            var wakesWithButtonQueued = 0
            for (i in 0 until down) {
                if (times[i] < t0) continue
                before++
                if (msgs[i] == 0x8001 && (queued[i] and 0x0004 /* QS_MOUSEBUTTON */) != 0) wakesWithButtonQueued++
            }
            out += "click ${k + 1}: WM_LBUTTONDOWN retrieved ${ms(times[down] - t0)} ms after SendInput; " +
                "$before message(s) retrieved first, $wakesWithButtonQueued of them wakes while a mouse button message was queued"
        }
        return out
    }
}
