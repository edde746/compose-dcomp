package dev.composedcomp.harness

import dev.composedcomp.sample.SampleContent

private const val CHILD_TIMEOUT_S = 220L

internal val sampleSuite = listOf(HarnessTest("the sample app renders and animates", body = ::sampleRenders))

internal val isolationSuite = listOf(
    HarnessTest("no AWT class is loaded", body = ::noAwtClasses),
    HarnessTest("everything works without the java.desktop module", body = ::noDesktopModule),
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
    val child = runHarnessChild("sample", "input", timeoutSeconds = CHILD_TIMEOUT_S, jvmArgs = listOf("-Xlog:class+load"))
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
    runHarnessChild(
        "sample", "input", "lifecycle",
        timeoutSeconds = CHILD_TIMEOUT_S,
        jvmArgs = listOf("--limit-modules", "java.base,java.logging,jdk.unsupported"),
    ).requireSuccess()
}
