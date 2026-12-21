package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.WindowSystemTheme
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val FAKE_PORTAL_PROPERTY = "compose.dcomp.portal.fake"

/**
 * L3-5: the Settings portal, against a stand-in on a private session bus: a child JVM runs [runWaylandPortalProbe]
 * with `DBUS_SESSION_BUS_ADDRESS` set to a `dbus-daemon` of this check's own, where `wl_fake_portal` (built beside the
 * native library from native/tests/wl_fake_portal.cpp) plays a version-1 portal: `Read` and `SettingChanged` only, as
 * xdg-desktop-portal 1.14 and earlier have, so `ReadOne` answers UnknownMethod.
 */
internal fun runL3Portal() {
    println("[L3-5] Checking the colour scheme against a version-1 Settings portal (Read only)...")
    val native = Path.of(checkNotNull(System.getProperty("compose.dcomp.native.path")) { "compose.dcomp.native.path is unset" })
    val fake = native.resolveSibling("wl_fake_portal")
    check(Files.isExecutable(fake)) { "L3-5 failed: $fake is missing; scripts/build_native_linux.sh builds it" }
    LineProcess(listOf("dbus-daemon", "--session", "--nofork", "--print-address=1")).use { bus ->
        val address = bus.expect("unix:")
        val r = runSubprocess(
            mainClass = "dev.composedcomp.harness.HarnessMainKt",
            extraJvmArgs = listOf("-D$FAKE_PORTAL_PROPERTY=$fake"),
            appArgs = listOf("wayland-portal-probe"),
            timeoutSeconds = 120L,
            stripDisplayEnv = true,
            extraEnv = mapOf("DBUS_SESSION_BUS_ADDRESS" to address),
        )
        r.output.lineSequence().filter { it.startsWith("[L3-5]") }.forEach { println("  $it") }
        check(r.exitCode == 0) { "L3-5 failed: the probe exited ${r.exitCode}\n${r.output.takeLast(3000)}" }
    }
    println("  PASS: a v1 portal's Read gave the initial scheme and each live change")
}

/** `wayland-portal-probe`: [runL3Portal]'s child, on the private bus, driving `wl_fake_portal`. */
internal fun runWaylandPortalProbe() {
    val failure = AtomicReference<String?>("the probe didn't run")
    LineProcess(listOf(checkNotNull(System.getProperty(FAKE_PORTAL_PROPERTY)), "1")).use { portal ->
        portal.expect("ready")
        val state = DirectCompositionWindowState(initialTitle = "compose-dcomp portal v1")
        suspend fun fake(command: String): String = withContext(Dispatchers.IO) { portal.command(command, if (command == "count") "reads" else "ok") }
        suspend fun counts(): Pair<Int, Int> = fake("count").split(' ').let { it[1].toInt() to it[3].toInt() }
        suspend fun until(what: String, timeoutMs: Long = 10_000L, condition: suspend () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (!condition()) {
                check(System.nanoTime() < deadline) { "$what: not within ${timeoutMs}ms (systemTheme ${state.systemTheme}, shellTheme ${state.shellTheme}, portal ${counts()})" }
                delay(20L)
            }
        }
        fun themes(want: WindowSystemTheme) = state.systemTheme == want && state.shellTheme == want
        runDirectCompositionWindow(
            state = state,
            config = DirectCompositionConfig(title = state.title, widthDp = 320, heightDp = 240),
            onCloseRequest = { state.close() },
        ) {
            Box(Modifier.fillMaxSize().background(Color(0xFF304050)))
            LaunchedEffect(Unit) {
                // Each part runs whatever the one before found, so a run shows every part that fails.
                val failures = mutableListOf<String>()
                suspend fun part(name: String, block: suspend () -> Unit) {
                    try {
                        block()
                    } catch (e: Throwable) {
                        failures.add("$name: ${e.message ?: e}")
                        println("[L3-5] $name FAILED: ${e.message ?: e}")
                    }
                }
                try {
                    part("v1 initial read") {
                        // A v1 portal answers ReadOne with UnknownMethod: the initial scheme must come from Read.
                        until("the initial read (colour-scheme 1)") { themes(WindowSystemTheme.Dark) }
                        println("[L3-5] initial: colour-scheme 1 -> systemTheme=${state.systemTheme}, shellTheme=${state.shellTheme}")
                        for ((value, want) in listOf(2 to WindowSystemTheme.Light, 1 to WindowSystemTheme.Dark)) {
                            fake("set $value")
                            until("SettingChanged to $value") { themes(want) }
                            println("[L3-5] live: SettingChanged $value -> systemTheme=${state.systemTheme}, shellTheme=${state.shellTheme}")
                        }
                    }
                    failure.set(failures.joinToString("; ").ifEmpty { null })
                } catch (e: Throwable) {
                    failure.set(e.message ?: e.toString())
                } finally {
                    state.close()
                }
            }
        }
    }
    failure.get()?.let { error("[L3-5] failed: $it") }
    println("[L3-5] PASSED")
}
