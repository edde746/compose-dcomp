package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionCloseReason
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionRunResult
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private const val COMPOSITOR_PID_PROPERTY = "compose.dcomp.harness.compositorPid"
private const val HOOK_MARK = "SESSION_END_HOOK"

internal val closeSuite = listOf(
    HarnessTest("the user's close request can be refused and has a reason", body = ::userClose),
    HarnessTest("closing from the app has no reason", body = ::appClose),
    HarnessTest("an uncaught effect exception ends the window as Failure") { hostFailure(inEffect = true) },
    HarnessTest("an uncaught composition exception ends the window as Failure") { hostFailure(inEffect = false) },
    HarnessTest("losing the compositor ends the window as WindowLost", body = ::windowLost),
    HarnessTest("the end of the Windows session runs shutdown hooks and UI tasks", body = ::sessionEnd),
)

@OptIn(UnsafeNativeHandleApi::class)
private fun DirectCompositionWindowScope.requestCloseAsUser() {
    when {
        isWindows -> Win32.postMessage(nativeSurfaceHandle, Win32.WM_CLOSE, 0L, 0L)
        Compositor.isSway -> Compositor.swaymsg("[app_id=\"$APP_ID\"] kill")
        else -> skip("only sway can close a window from outside")
    }
}

private fun userClose() {
    val reasons = mutableListOf<DirectCompositionCloseReason>()
    val result = harnessWindow(onCloseRequest = { reasons += it }) {
        awaitShown()
        repeat(2) { i ->
            requestCloseAsUser()
            eventually("close request ${i + 1}") { reasons.size == i + 1 }
            awaitCommit("the window to go on after a refused close") { requestCommit() }
        }
    }
    check(reasons.all { it == DirectCompositionCloseReason.User }) { "Reasons: $reasons" }
    check(result.closeReason == DirectCompositionCloseReason.User) { "closeReason is ${result.closeReason}" }
}

private fun appClose() {
    val result = harnessWindow(onCloseRequest = { error("Close requested: $it") }) { awaitShown() }
    check(result.closeReason == null) { "closeReason is ${result.closeReason}" }
}

/** Records the close requests and closes only after some more work on the UI thread, as an app's shutdown does. */
private class Shutdown(private val state: DirectCompositionWindowState) {
    val reasons = mutableListOf<DirectCompositionCloseReason>()
    private var uiWorkFinished = false

    fun onCloseRequest(reason: DirectCompositionCloseReason) {
        reasons += reason
        CoroutineScope(Dispatchers.Main).launch {
            withContext(Dispatchers.Default) { delay(100L) }
            state.title = "requests to a dead window do nothing"
            uiWorkFinished = true
            state.close()
        }
    }

    fun requireOnly(result: DirectCompositionRunResult, isExpected: (DirectCompositionCloseReason) -> Boolean) {
        check(reasons.size == 1 && isExpected(reasons.single())) { "Close requests: $reasons" }
        check(result.closeReason == reasons.single()) { "closeReason is ${result.closeReason}, requested ${reasons.single()}" }
        check(uiWorkFinished) { "The UI thread did not finish the app's work before the window was torn down" }
        checkNotNull(state.capturePlacement()) { "The last placement was not kept" }
    }
}

private fun hostFailure(inEffect: Boolean) {
    val boom = IllegalStateException("expected fatal")
    val explode = mutableStateOf(false)
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp harness")
    val shutdown = Shutdown(state)
    val handled = mutableListOf<Throwable>()
    val result = runDirectCompositionWindow(
        state = state,
        config = harnessConfig(),
        exceptionHandler = DirectCompositionExceptionHandler { handled += it },
        onCloseRequest = shutdown::onCloseRequest,
        // Later than opening, whose failures are thrown.
        onReady = { explode.value = true },
    ) {
        Box(Modifier.fillMaxSize().background(PanelColor))
        if (explode.value) {
            if (inEffect) LaunchedEffect(Unit) { throw boom } else throw boom
        }
    }
    fun isBoom(t: Throwable) = generateSequence(t) { it.cause }.any { it === boom }
    shutdown.requireOnly(result) { it is DirectCompositionCloseReason.Failure && isBoom(it.cause) }
    check(handled.any(::isBoom)) { "The exception handler got $handled" }
    result.requireClean()
    harnessWindow { awaitShown() } // the process can still open windows
}

/** Kills a sway of this check's own while a child JVM shows a window on it. */
private fun windowLost() {
    if (isWindows) skip("Wayland only")
    if (!Compositor.hasTool("sway")) skip("sway is not installed")
    val runtime = Files.createTempDirectory("harness-sway")
    try {
        val config = runtime.resolve("config")
        Files.writeString(config, "xwayland disable\noutput HEADLESS-1 resolution 1280x800\n")
        val builder = ProcessBuilder("sway", "-c", config.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            keys.removeAll(setOf("DISPLAY", "WAYLAND_DISPLAY", "SWAYSOCK"))
            put("XDG_RUNTIME_DIR", runtime.toString())
            put("WLR_BACKENDS", "headless")
            put("WLR_LIBINPUT_NO_DEVICES", "1")
            put("WLR_RENDERER_ALLOW_SOFTWARE", "1")
            put("LIBGL_ALWAYS_SOFTWARE", "1")
        }
        val sway = builder.start()
        try {
            val deadline = System.nanoTime() + 10_000_000_000L
            var display: String? = null
            while (display == null && sway.isAlive && System.nanoTime() < deadline) {
                Thread.sleep(50L)
                display = Files.newDirectoryStream(runtime, "wayland-?").use { files -> files.firstOrNull()?.fileName?.toString() }
            }
            if (display == null) skip("a second, headless sway does not start here")
            runHarnessChild(
                "probe-window-lost",
                timeoutSeconds = 60L,
                jvmArgs = listOf("-D$COMPOSITOR_PID_PROPERTY=${sway.pid()}"),
            ) {
                it["XDG_RUNTIME_DIR"] = runtime.toString()
                it["WAYLAND_DISPLAY"] = display
                it["LIBGL_ALWAYS_SOFTWARE"] = "1"
            }.requireSuccess()
        } finally {
            killAndWait(sway)
        }
    } finally {
        Files.walk(runtime).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

/** `probe-window-lost`, [windowLost]'s child. */
internal fun runWindowLostProbe() {
    val compositor = ProcessHandle.of(System.getProperty(COMPOSITOR_PID_PROPERTY).toLong()).orElseThrow()
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp harness")
    val shutdown = Shutdown(state)
    val handled = mutableListOf<Throwable>()
    val result = runDirectCompositionWindow(
        state = state,
        config = harnessConfig(),
        exceptionHandler = DirectCompositionExceptionHandler { handled += it },
        onCloseRequest = shutdown::onCloseRequest,
    ) {
        Box(Modifier.fillMaxSize().background(PanelColor))
        LaunchedEffect(Unit) {
            awaitShown()
            compositor.destroyForcibly()
        }
    }
    shutdown.requireOnly(result) { it == DirectCompositionCloseReason.WindowLost }
    check(handled.isEmpty()) { "A lost window is not an exception: $handled" }
}

private fun sessionEnd() {
    windowsOnly()
    val child = runHarnessChild("probe-session-end", timeoutSeconds = 60L)
    check("$HOOK_MARK uiTasksRan=true" in child.output) {
        "The shutdown hook did not run or saw a dead UI thread:\n${child.output.takeLast(5_000)}"
    }
    check(child.exitCode == 128 + 15) { "The JVM exited with ${child.exitCode}, not as for SIGTERM:\n${child.output.takeLast(5_000)}" }
}

/** `probe-session-end`, [sessionEnd]'s child: gets the message Windows sends at logoff. */
@OptIn(UnsafeNativeHandleApi::class)
internal fun runSessionEndProbe() {
    val uiTasks = AtomicInteger()
    Runtime.getRuntime().addShutdownHook(thread(start = false) {
        val target = uiTasks.get() + 5
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L)
        while (uiTasks.get() < target && System.nanoTime() < deadline) Thread.sleep(10L)
        println("$HOOK_MARK uiTasksRan=${uiTasks.get() >= target}")
    })
    CoroutineScope(Dispatchers.Main).launch {
        while (true) {
            withContext(Dispatchers.Default) { delay(10L) }
            uiTasks.incrementAndGet()
        }
    }
    runDirectCompositionWindow(config = harnessConfig()) {
        Box(Modifier.fillMaxSize().background(PanelColor))
        LaunchedEffect(Unit) {
            awaitShown()
            Win32.postMessage(nativeSurfaceHandle, Win32.WM_ENDSESSION, 1L, 0L)
        }
    }
    error("The window closed instead of the JVM ending")
}
