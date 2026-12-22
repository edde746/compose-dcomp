package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import dev.composedcomp.ClientSideWindowFrame
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.coroutines.EmptyCoroutineContext

internal val lifecycleSuite = listOf(
    HarnessTest("Dispatchers.Main works before, during and between windows", ::mainDispatcher),
    HarnessTest("effects run their finally blocks when the window closes", ::effectsAreCancelledOnClose),
    HarnessTest("draw and input exceptions are reported and survived", ::survivableExceptions),
    HarnessTest("an uncaught effect exception is reported and ends the window", { fatalException(inEffect = true) }),
    HarnessTest("an uncaught composition exception is reported and ends the window", { fatalException(inEffect = false) }),
    HarnessTest("content keeps its state across chrome and fullscreen changes", ::contentIdentity),
    HarnessTest("bare commits are not counted as drawn frames", ::bareCommits),
    HarnessTest("a busy main dispatcher does not starve frames", ::yieldLoop),
)

private fun mainDispatcher() {
    val uiThread = Thread.currentThread()
    val scope = CoroutineScope(Dispatchers.Main)
    val order = mutableListOf<Int>()
    val threads = mutableSetOf<Thread>()
    var ticks = 0
    try {
        repeat(3) { i ->
            scope.launch {
                threads += Thread.currentThread()
                order += i
            }
        }
        scope.launch {
            while (true) {
                delay(10L)
                ticks++
            }
        }
        check(order.isEmpty()) { "Work ran before a window owned the main thread" }
        harnessWindow {
            eventually("work queued before the window") { order.size == 3 }
            check(order == listOf(0, 1, 2)) { "Ran out of order: $order" }
            withContext(Dispatchers.Default) { withContext(Dispatchers.Main) { threads += Thread.currentThread() } }
            check(threads == setOf(uiThread)) { "Dispatchers.Main ran on $threads" }
            eventually("an application-scoped job to run") { ticks > 0 }
        }
        val between = ticks
        harnessWindow { eventually("the job to continue in the next window") { ticks > between + 2 } }
    } finally {
        scope.cancel()
    }
}

private fun effectsAreCancelledOnClose() {
    val finished = mutableListOf<String>()
    val started = mutableListOf<String>()
    suspend fun runUntilCancelled(name: String) {
        started += name
        try {
            awaitCancellation()
        } finally {
            finished += name
        }
    }
    harnessWindow(content = {
        LaunchedEffect(Unit) { runUntilCancelled("LaunchedEffect") }
        val scope = rememberCoroutineScope()
        DisposableEffect(Unit) {
            scope.launch { runUntilCancelled("rememberCoroutineScope") }
            onDispose { finished += "onDispose" }
        }
        Box(Modifier.fillMaxSize().background(PanelColor))
    }) {
        awaitShown()
        eventually("all effects to start") { started.size == 2 }
        check(finished.isEmpty()) { "Finished early: $finished" }
    }
    // The window's own shutdown must have run them: nothing pumps the main thread any more.
    val expected = setOf("LaunchedEffect", "rememberCoroutineScope", "onDispose")
    check(finished.toSet() == expected) { "Finally blocks that ran before the call returned: $finished" }
}

@OptIn(InternalComposeUiApi::class)
private fun survivableExceptions() {
    val throwInDraw = mutableStateOf(false)
    val color = mutableStateOf(PanelColor)
    val target = FocusTarget()
    val reported = mutableListOf<String?>()
    harnessWindow(
        isExpectedException = { t -> t.message.orEmpty().startsWith("expected").also { if (it) reported += t.message } },
        content = {
            Box(
                target.modifier.fillMaxSize()
                    .drawBehind {
                        if (throwInDraw.value) error("expected draw")
                        drawRect(color.value)
                    }
                    .onKeyEvent { error("expected input") }
                    .focusable(),
            )
        },
    ) {
        awaitShown()
        target.focus()
        throwInDraw.value = true
        eventually("the draw exception") { "expected draw" in reported }
        awaitNewFrame("a frame after the draw exception") {
            throwInDraw.value = false
            color.value = Color.DarkGray
        }
        Dispatchers.Main.dispatch(EmptyCoroutineContext) {
            sendKeyEvent(KeyEvent(Key.A, KeyEventType.KeyDown))
        }
        eventually("the input exception") { "expected input" in reported }
        awaitNewFrame("a frame after the input exception") { color.value = Color.White }
    }
}

private fun fatalException(inEffect: Boolean) {
    val boom = IllegalStateException("expected fatal")
    val explode = mutableStateOf(false)
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp harness")
    val handled = mutableListOf<Throwable>()
    val thrown = runCatching {
        runDirectCompositionWindow(
            state = state,
            config = harnessConfig(),
            exceptionHandler = DirectCompositionExceptionHandler { handled += it },
            // Later than startup, whose exceptions bypass the handler.
            onReady = { explode.value = true },
        ) {
            Box(Modifier.fillMaxSize().background(PanelColor))
            if (explode.value) {
                if (inEffect) LaunchedEffect(Unit) { throw boom } else throw boom
            }
        }
    }.exceptionOrNull()
    check(handled.any { it === boom }) { "The handler got $handled" }
    check(generateSequence(thrown) { it.cause }.any { it === boom }) { "runDirectCompositionWindow ended with $thrown" }
    harnessWindow { awaitShown() } // the process can still open windows
}

private fun contentIdentity() {
    val showChrome = mutableStateOf(true)
    var token: Any? = null
    var disposed = false
    harnessWindow(content = {
        ClientSideWindowFrame(
            scope = this,
            resizable = true,
            onCloseRequest = { windowState.close() },
            showChrome = showChrome.value,
        ) {
            val remembered = remember { Any() }
            SideEffect { token = remembered }
            DisposableEffect(Unit) { onDispose { disposed = true } }
            Box(Modifier.fillMaxSize().background(PanelColor))
        }
    }) {
        awaitShown()
        val original = checkNotNull(token)
        awaitNewFrame("a frame without chrome") { showChrome.value = false }
        awaitNewFrame("a frame with chrome") { showChrome.value = true }
        for (mode in listOf(WindowPlacementMode.Fullscreen, WindowPlacementMode.Normal)) {
            windowState.placementMode = mode
            eventually("$mode") { windowState.confirmedPlacementMode == mode }
        }
        awaitCommit("a commit after the mode changes") { requestCommit() }
        check(token === original && !disposed) { "The content was recreated" }
    }
}

private fun bareCommits() {
    var drawn = 0
    harnessWindow(onFramePresented = { drawn++ }) {
        awaitShown()
        awaitIdle()
        val before = windowState.telemetry
        val drawnBefore = drawn
        val first = awaitCommit("a first bare commit") { requestCommit() }
        val second = awaitCommit("a second bare commit") { requestCommit() }
        for (t in listOf(first, second)) {
            check(t.composePresentCount == before.composePresentCount && t.lastFrameNanos == before.lastFrameNanos) {
                "A bare commit changed the frame telemetry: $before -> $t"
            }
        }
        check(second.parentCommitCount == before.parentCommitCount + 2L) { "Commits not counted: $before -> $second" }
        check(second.lastCommitNanos > first.lastCommitNanos && first.lastCommitNanos > before.lastCommitNanos) {
            "Commit times do not advance: $before, $first, $second"
        }
        check(drawn == drawnBefore) { "onFramePresented ran for a bare commit" }
    }
}

/** Waits until no frame has been drawn for a while. */
private suspend fun DirectCompositionWindowScope.awaitIdle() {
    var last = -1L
    var since = System.nanoTime()
    eventually("the window to become idle") {
        val now = windowState.telemetry.parentCommitCount
        if (now != last) {
            last = now
            since = System.nanoTime()
        }
        System.nanoTime() - since > 150_000_000L
    }
}

private fun yieldLoop() {
    var frames = 0
    harnessWindow(content = { YieldingContent { frames++ } }) {
        awaitShown()
        eventually("30 animation frames next to a yield() loop") { frames >= 30 }
    }
}

@Composable
private fun YieldingContent(onFrame: () -> Unit) {
    val tick = remember { mutableStateOf(0L) }
    // On Dispatchers.Main: Compose's own effect dispatcher never leaves performFrame() while an effect keeps yielding.
    LaunchedEffect(Unit) { withContext(Dispatchers.Main) { while (isActive) yield() } }
    LaunchedEffect(Unit) {
        while (true) {
            withFrameNanos { tick.value = it }
            onFrame()
        }
    }
    Box(Modifier.fillMaxSize().drawBehind { drawRect(PanelColor, alpha = if (tick.value % 2L == 0L) 1f else 0.99f) })
}
