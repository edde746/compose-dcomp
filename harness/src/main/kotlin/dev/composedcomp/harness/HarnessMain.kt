package dev.composedcomp.harness

import java.util.Locale
import kotlin.concurrent.thread
import kotlin.system.exitProcess

internal val isWindows: Boolean = System.getProperty("os.name", "").lowercase(Locale.ROOT).startsWith("windows")

/** Ends a check as SKIP: the machine cannot run it. Never use it for a wrong result. */
internal class SkipException(reason: String) : RuntimeException(reason)

internal fun skip(reason: String): Nothing = throw SkipException(reason)

internal fun windowsOnly() {
    if (!isWindows) skip("Windows only")
}

internal class HarnessTest(val name: String, val timeoutSeconds: Long = 240L, val body: () -> Unit)

private val suites: Map<String, List<HarnessTest>> = linkedMapOf(
    "planes" to planesSuite,
    "resize" to resizeSuite,
    "pacing" to pacingSuite,
    "recovery" to recoverySuite,
    "window" to windowSuite,
    "input" to inputSuite,
    "clipboard" to clipboardSuite,
    "ime" to imeSuite,
    "lifecycle" to lifecycleSuite,
    "close" to closeSuite,
    "stress" to stressSuite,
    "sample" to sampleSuite,
    "apply" to applySuite,
    "portal" to portalSuite,
    "warp" to warpSuite,
    "isolation" to isolationSuite,
)

/**
 * Not part of `all`. The `shelltheme` suites switch the desktop's colour scheme: on Windows they change the account's
 * setting for a moment, so run them on a test machine or account, and `shelltheme-restore` after a killed run.
 */
private val optInSuites: Map<String, List<HarnessTest>> = mapOf(
    "apply-1" to listOf(applySuite[0]),
    "apply-2" to listOf(applySuite[1]),
    "apply-3" to listOf(applySuite[2]),
    "shelltheme" to listOf(HarnessTest("themes follow a live change of the setting", 600L, ::runShellThemeSuite)),
    "shelltheme-settings" to listOf(HarnessTest("shellTheme follows Windows' Settings app", 600L, ::runShellThemeSettingsSuite)),
    "shelltheme-restore" to listOf(HarnessTest("the setting of a killed run is put back", 600L, ::runShellThemeRestore)),
)

/** What the checks run in a JVM of their own, through [runHarnessChild]. */
private val probes: Map<String, () -> Unit> = mapOf(
    "probe-icons" to ::runWaylandIconProbe,
    "probe-portal" to ::runWaylandPortalProbe,
    "probe-session-end" to ::runSessionEndProbe,
    "probe-window-lost" to ::runWindowLostProbe,
    "probe-warp-preshow" to ::runWarpPreShowProbe,
    "probe-warp-preshow-close" to ::runWarpPreShowCloseProbe,
    "probe-warp-minimized-close" to { runWarpMinimizedProbe(restore = false) },
    "probe-warp-minimized-restore" to { runWarpMinimizedProbe(restore = true) },
    "probe-shelltheme" to ::runShellThemeSession,
)

/**
 * Window-level verification on a real desktop session: `HarnessMainKt [suite...]`, default `all`.
 * Exit code 0 = no failures (skipped checks are listed), 1 = failures, 2 = a check hung.
 */
fun main(args: Array<String>) {
    args.singleOrNull()?.let(probes::get)?.let { probe ->
        probe()
        exitProcess(0)
    }
    val requested = args.toList().ifEmpty { listOf("all") }
    val everySuite = suites + optInSuites
    val unknown = requested.filter { it != "all" && it !in everySuite }
    require(unknown.isEmpty()) {
        "Unknown suites $unknown; available: all ${suites.keys.joinToString(" ")}; opt-in: ${optInSuites.keys.joinToString(" ")}"
    }
    val selected = everySuite.filterKeys { it in requested || ("all" in requested && it in suites) }

    if (!isWindows) Compositor.prepare()

    var passed = 0
    val failed = mutableListOf<String>()
    val skipped = mutableListOf<String>()
    for ((suite, tests) in selected) {
        for (test in tests) {
            val id = "$suite: ${test.name}"
            println("RUN  $id")
            val watchdog = startWatchdog(id, test.timeoutSeconds)
            try {
                test.body()
                passed++
                println("PASS $id")
            } catch (e: SkipException) {
                skipped += id
                println("SKIP $id -- ${e.message}")
            } catch (t: Throwable) {
                failed += id
                println("FAIL $id -- ${t.stackTraceToString()}")
            } finally {
                watchdog.interrupt()
            }
        }
    }

    println("RESULT passed=$passed failed=${failed.size} skipped=${skipped.size}")
    skipped.forEach { println("  SKIPPED $it") }
    failed.forEach { println("  FAILED  $it") }
    exitProcess(if (failed.isEmpty()) 0 else 1)
}

private fun startWatchdog(id: String, timeoutSeconds: Long): Thread = thread(isDaemon = true, name = "harness-watchdog") {
    try {
        Thread.sleep(timeoutSeconds * 1_000L)
    } catch (_: InterruptedException) {
        return@thread
    }
    println("HANG $id did not finish within ${timeoutSeconds}s")
    for ((t, stack) in Thread.getAllStackTraces()) {
        println("\"${t.name}\"\n" + stack.joinToString("\n") { "    at $it" })
    }
    System.out.flush()
    Runtime.getRuntime().halt(2)
}
