package dev.composedcomp.harness

import dev.composedcomp.sample.SampleContent
import java.io.File
import java.util.concurrent.TimeUnit

internal val sampleSuite = listOf(HarnessTest("the sample app renders and animates", ::sampleRenders))

internal val isolationSuite = listOf(
    HarnessTest("no AWT class is loaded", ::noAwtClasses),
    HarnessTest("everything works without the java.desktop module", ::noDesktopModule),
)

private fun sampleRenders() {
    harnessWindow(config = harnessConfig(widthDp = 960, heightDp = 640), content = { SampleContent() }) {
        awaitShown()
        val start = windowState.telemetry.composePresentCount
        eventually("30 animated frames", 20_000L) { windowState.telemetry.composePresentCount >= start + 30L }
        awaitPixels("the sample with its underlay") { frame ->
            val green = (0 until frame.height).sumOf { y -> (0 until frame.width).count { x -> frame.isGreen(x, y) } }
            when {
                !frame.composeMatchesClient() -> "the Compose frame does not match the client area"
                green < 500 -> "only $green pixels of the underlay's border are visible"
                else -> null
            }
        }
    }
}

private val awtPrefixes = listOf("java.awt.", "javax.swing.", "sun.awt.", "sun.java2d.", "java.beans.", "sun.lwawt.")

private fun noAwtClasses() {
    val child = runChild(listOf("-Xlog:class+load"), listOf("sample", "input"))
    val loaded = child.output.lineSequence()
        .filter { "[class,load]" in it }
        .mapNotNull { Regex("\\] ([\\w.$]+) source:").find(it)?.groupValues?.get(1) }
        .toSet()
    check("java.lang.Object" in loaded) { "The class loading log could not be parsed:\n${child.output.takeLast(20_000)}" }
    val awt = loaded.filter { name -> awtPrefixes.any(name::startsWith) }
    check(awt.isEmpty()) { "Loaded AWT classes: $awt" }
    child.requireSuccess()
}

private fun noDesktopModule() {
    runChild(
        listOf("--limit-modules", "java.base,java.logging,jdk.unsupported"),
        listOf("sample", "input", "lifecycle"),
    ).requireSuccess()
}

private class Child(val exitCode: Int, val output: String) {
    fun requireSuccess() {
        val report = output.lineSequence().filterNot { "[class,load]" in it }.joinToString("\n")
        check(exitCode == 0) { "Child harness exited with $exitCode:\n${report.takeLast(20_000)}" }
    }
}

/** Runs [suites] in a fresh JVM with the same native libraries. */
private fun runChild(jvmArgs: List<String>, suites: List<String>): Child {
    val properties = listOf("compose.dcomp.native.path", "compose.dcomp.testkit.path")
        .mapNotNull { key -> System.getProperty(key)?.let { "-D$key=$it" } }
    val java = File(System.getProperty("java.home"), "bin/java").path
    val command = listOf(java, "--enable-native-access=ALL-UNNAMED") + jvmArgs + properties +
        listOf("-cp", System.getProperty("java.class.path"), "dev.composedcomp.harness.HarnessMainKt") + suites
    val log = File.createTempFile("harness-child", ".log")
    try {
        val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log)
        builder.environment().remove("DISPLAY") // no XWayland fallback
        val process = builder.start()
        if (!process.waitFor(CHILD_TIMEOUT_S, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor()
            error("Child harness did not finish within $CHILD_TIMEOUT_S s:\n${log.readText().takeLast(20_000)}")
        }
        return Child(process.exitValue(), log.readText())
    } finally {
        log.delete()
    }
}

private const val CHILD_TIMEOUT_S = 220L
