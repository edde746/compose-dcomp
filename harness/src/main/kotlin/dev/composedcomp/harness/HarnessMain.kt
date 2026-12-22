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

internal class HarnessTest(val name: String, val body: () -> Unit)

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
    "stress" to stressSuite,
    "sample" to sampleSuite,
    "isolation" to isolationSuite,
)

private const val TEST_TIMEOUT_MS = 240_000L

/**
 * Window-level verification on a real desktop session: `HarnessMainKt [suite...]`, default `all`.
 * Exit code 0 = no failures (skipped checks are listed), 1 = failures, 2 = a check hung.
 */
fun main(args: Array<String>) {
    val requested = args.toList().ifEmpty { listOf("all") }
    val unknown = requested.filter { it != "all" && it !in suites }
    require(unknown.isEmpty()) { "Unknown suites $unknown; available: all ${suites.keys.joinToString(" ")}" }
    val selected = if ("all" in requested) suites else suites.filterKeys { it in requested }

    if (!isWindows) Compositor.prepare()

    var passed = 0
    val failed = mutableListOf<String>()
    val skipped = mutableListOf<String>()
    for ((suite, tests) in selected) {
        for (test in tests) {
            val id = "$suite: ${test.name}"
            println("RUN  $id")
            val watchdog = startWatchdog(id)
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

private fun startWatchdog(id: String): Thread = thread(isDaemon = true, name = "harness-watchdog") {
    try {
        Thread.sleep(TEST_TIMEOUT_MS)
    } catch (_: InterruptedException) {
        return@thread
    }
    println("HANG $id did not finish within ${TEST_TIMEOUT_MS / 1000}s")
    for ((t, stack) in Thread.getAllStackTraces()) {
        println("\"${t.name}\"\n" + stack.joinToString("\n") { "    at $it" })
    }
    System.out.flush()
    Runtime.getRuntime().halt(2)
}
