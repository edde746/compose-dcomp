package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import dev.composedcomp.ClientSideWindowFrame
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.WindowPlacementMode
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
    HarnessTest("Dispatchers.Main works before, during and between windows", body = ::mainDispatcher),
    HarnessTest("a page's effects find the content its layout composed", body = ::effectsFollowLayout),
    HarnessTest("effects run their finally blocks when the window closes", body = ::effectsAreCancelledOnClose),
    HarnessTest("draw and input exceptions are reported and survived", body = ::survivableExceptions),
    HarnessTest("content keeps its state across chrome and fullscreen changes", body = ::contentIdentity),
    HarnessTest("bare commits are not counted as drawn frames", body = ::bareCommits),
    HarnessTest("a busy main dispatcher does not starve frames", body = ::yieldLoop),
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

/** What the pages of [effectsFollowLayout] saw, by page. */
private class OpenedPages {
    val shown = mutableIntStateOf(0)
    val laidOut = mutableMapOf<Int, IntSize>()
    val laidOutInEffect = mutableMapOf<Int, IntSize?>()
    val focusGranted = mutableMapOf<Int, Boolean>()
    val keys = mutableListOf<Int>()
}

/** Asks once for focus as it opens. The element that gets it composes during layout, and opens the next page on Enter. */
@Composable
private fun PageFocusedOnOpen(pages: OpenedPages, page: Int) {
    val target = remember { FocusRequester() }
    BoxWithConstraints(Modifier.fillMaxSize().background(PanelColor)) {
        Box(
            Modifier.fillMaxSize().focusRequester(target).onSizeChanged { pages.laidOut[page] = it }
                .onKeyEvent { event ->
                    if (event.key != Key.Enter) return@onKeyEvent false
                    if (event.type == KeyEventType.KeyDown) {
                        pages.keys += page
                        pages.shown.intValue = page + 1
                    }
                    true
                }
                .focusable(),
        )
    }
    LaunchedEffect(Unit) {
        pages.laidOutInEffect[page] = pages.laidOut[page]
        pages.focusGranted[page] = target.requestFocus()
    }
}

@OptIn(InternalComposeUiApi::class)
private fun effectsFollowLayout() {
    val pages = OpenedPages()
    harnessWindow(content = {
        val page = pages.shown.intValue
        if (page > 0) key(page) { PageFocusedOnOpen(pages, page) }
    }) {
        awaitShown()
        awaitIdle()
        // The first page opens from a state change, the others from a key press in the page before.
        pages.shown.intValue = 1
        for (page in 1..3) {
            eventually("the effect of page $page") { page in pages.focusGranted }
            check(pages.focusGranted[page] == true) { "Page $page could not focus its content as it opened" }
            check(pages.laidOutInEffect[page] == windowState.sizePx) {
                "Page $page measured ${pages.laidOutInEffect[page]} in a ${windowState.sizePx} window"
            }
            check(sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))) { "Page $page did not get the key" }
            sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
        }
        check(pages.keys == listOf(1, 2, 3)) { "Pages that got the key: ${pages.keys}" }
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
