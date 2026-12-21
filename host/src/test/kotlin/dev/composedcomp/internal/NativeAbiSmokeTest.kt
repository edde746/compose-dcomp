package dev.composedcomp.internal

import java.lang.foreign.MemorySegment
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val isWindows = System.getProperty("os.name", "").lowercase(Locale.ROOT).contains("win")
private val libName = if (isWindows) "dcomp_host.dll" else "libdcomp_host.so"

/**
 * The staged host/native pair, without a window: `:host:nativeSmokeTest`, which runs these against the host jar with
 * the native library built beside it bundled, and the last ABI-4 release's native library.
 */
class NativeAbiSmokeTest {
    @Test
    fun theBundledLibraryLoadsAndAnswersItsAbi5Exports() {
        val resource = "/natives/${DcompNative.currentArchTag()}/$libName"
        assertNotNull(DcompNative::class.java.getResource(resource), "the host jar on the classpath bundles $resource")
        val native = DcompNative.load()
        assertEquals(DcompAbi.ABI_VERSION, native.getAbiVersion())

        val shell = native.getShellTheme()
        assertTrue(shell in 0..2, "dcomp_get_shell_theme returned $shell, not a DcompSystemTheme")
        if (!isWindows) assertEquals(native.getSystemTheme(), shell, "Linux's shell theme is the portal's, as the system theme is")

        // The sized icon export binds and checks its arguments: no window is an invalid argument.
        assertEquals(DcompAbi.ERR_INVALID_ARG, native.setIconBgra(MemorySegment.NULL, DcompAbi.ICON_SIZE_SMALL, ByteArray(4), 1, 1))
    }

    @Test
    fun anAbi4LibraryFailsToLoadWithTheVersionMismatch() {
        val abi4 = Path.of(checkNotNull(System.getProperty("compose.dcomp.smoke.abi4Native")) { "compose.dcomp.smoke.abi4Native is unset" })
        assertTrue(Files.isRegularFile(abi4), "$abi4 is the ABI-4 library")
        val java = Path.of(System.getProperty("java.home"), "bin", if (isWindows) "java.exe" else "java")
        // A JVM of its own: this one may have loaded the ABI-5 library already. Its output goes to a file, so the wait
        // below is bounded however the child behaves; one still running at the deadline is killed.
        val log = Files.createTempFile("native-abi-probe", ".log")
        val process = ProcessBuilder(
            java.toString(),
            "--enable-native-access=ALL-UNNAMED",
            "-Dcompose.dcomp.native.path=$abi4",
            "-cp",
            checkNotNull(System.getProperty("compose.dcomp.smoke.classpath")) { "compose.dcomp.smoke.classpath is unset" },
            NativeAbiProbe::class.java.name,
        ).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        val ended = process.waitFor(60L, TimeUnit.SECONDS)
        if (!ended) {
            process.destroyForcibly()
            process.waitFor(10L, TimeUnit.SECONDS)
        }
        val output = Files.readString(log)
        Files.deleteIfExists(log)
        assertTrue(ended, "the probe JVM didn't end within 60 s and was killed: $output")
        assertEquals(NativeAbiProbe.LOAD_FAILED, process.exitValue(), output)
        assertContains(output, "java.lang.IllegalStateException: $libName ABI mismatch: expected ${DcompAbi.ABI_VERSION}, got 4")
        assertFalse(output.contains("UnsatisfiedLinkError"), output)
    }
}

/** Loads the native library `-Dcompose.dcomp.native.path` names and prints what happened. */
object NativeAbiProbe {
    const val LOAD_FAILED = 3

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            println("loaded ABI ${DcompNative.load().getAbiVersion()}")
        } catch (t: Throwable) {
            println("${t.javaClass.name}: ${t.message}")
            exitProcess(LOAD_FAILED)
        }
    }
}
