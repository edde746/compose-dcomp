package dev.composedcomp.testkit

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/** Bindings for `native/testkit/dcomp_testkit.h`. */
internal object TestkitNative {
    const val OK: Int = 0

    val isWindows: Boolean = System.getProperty("os.name", "").lowercase(Locale.ROOT).startsWith("windows")

    private val linker = Linker.nativeLinker()
    private val lookup = SymbolLookup.libraryLookup(resolveLibrary(), Arena.global())

    private val createHandle: MethodHandle =
        if (isWindows) {
            bind("dcomp_synth_create", int, long, int, int, pointer)
        } else {
            bind("dcomp_synth_create", int, long, long, int, int, pointer)
        }
    private val destroyHandle = bind("dcomp_synth_destroy", null, pointer)
    private val resizeHandle = bind("dcomp_synth_resize", int, pointer, int, int)
    private val renderHandle = bind("dcomp_synth_render_frame", int, pointer, ValueLayout.JAVA_FLOAT)
    private val presentCountHandle = bind("dcomp_synth_get_present_count", long, pointer)
    private val swapchainHandle by lazy { bind("dcomp_synth_get_swapchain", long, pointer) }
    private val captureHandle by lazy { bind("dcomp_capture_client_bgra", int, long, pointer, int, pointer, pointer) }

    private val int get() = ValueLayout.JAVA_INT
    private val long get() = ValueLayout.JAVA_LONG
    private val pointer get() = ValueLayout.ADDRESS

    fun createForDevice(device: Long, width: Int, height: Int): MemorySegment = Arena.ofConfined().use { arena ->
        val out = arena.allocate(ValueLayout.ADDRESS)
        val res = createHandle.invokeExact(device, width, height, out) as Int
        check(res == OK) { "dcomp_synth_create failed ($res)" }
        out.get(ValueLayout.ADDRESS, 0L)
    }

    fun createForSurface(display: Long, surface: Long, width: Int, height: Int): MemorySegment =
        Arena.ofConfined().use { arena ->
            val out = arena.allocate(ValueLayout.ADDRESS)
            val res = createHandle.invokeExact(display, surface, width, height, out) as Int
            check(res == OK) { "dcomp_synth_create failed ($res)" }
            out.get(ValueLayout.ADDRESS, 0L)
        }

    fun destroy(synth: MemorySegment) { destroyHandle.invokeExact(synth) }
    fun swapchain(synth: MemorySegment): Long = swapchainHandle.invokeExact(synth) as Long
    fun resize(synth: MemorySegment, width: Int, height: Int): Int = resizeHandle.invokeExact(synth, width, height) as Int
    fun renderFrame(synth: MemorySegment, phase: Float): Int = renderHandle.invokeExact(synth, phase) as Int
    fun presentCount(synth: MemorySegment): Long = presentCountHandle.invokeExact(synth) as Long
    fun capture(hwnd: Long, out: MemorySegment, bytes: Int, width: MemorySegment, height: MemorySegment): Int =
        captureHandle.invokeExact(hwnd, out, bytes, width, height) as Int

    private fun bind(name: String, result: MemoryLayout?, vararg args: MemoryLayout): MethodHandle {
        val symbol = lookup.find(name).orElseThrow { UnsatisfiedLinkError("dcomp_testkit does not export $name") }
        val descriptor = if (result == null) FunctionDescriptor.ofVoid(*args) else FunctionDescriptor.of(result, *args)
        return linker.downcallHandle(symbol, descriptor)
    }

    private fun resolveLibrary(): Path {
        System.getProperty("compose.dcomp.testkit.path")?.let { return Path.of(it).toAbsolutePath() }
        val fileName = if (isWindows) "dcomp_testkit.dll" else "libdcomp_testkit.so"
        val osArch = System.getProperty("os.arch", "").lowercase(Locale.ROOT)
        val arch = if (osArch == "aarch64" || osArch == "arm64") "arm64" else "x64"
        val candidates = listOfNotNull(
            System.getProperty("compose.dcomp.native.path")?.let { Path.of(it).resolveSibling(fileName) },
            Path.of("native/build/$arch/$fileName"),
            Path.of("../native/build/$arch/$fileName"),
        )
        return candidates.firstOrNull(Files::isRegularFile)?.toAbsolutePath()
            ?: error("$fileName not found in $candidates; build native/ or set -Dcompose.dcomp.testkit.path")
    }
}
