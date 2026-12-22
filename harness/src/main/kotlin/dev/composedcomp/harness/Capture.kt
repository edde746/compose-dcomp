package dev.composedcomp.harness

import androidx.compose.ui.graphics.Color
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.testkit.ClientCapture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal const val MARKER_PX = 16
internal val MarkerColor = Color(0xFFFF00FF)

internal enum class Edge { Left, Top, Right, Bottom }

/** Client-area pixels as the compositor showed them. */
internal class Frame(val width: Int, val height: Int, private val bgra: ByteArray) {
    /** 0xRRGGBB. */
    fun rgb(x: Int, y: Int): Int {
        val i = (y * width + x) * 4
        return (bgra[i + 2].toInt() and 0xFF shl 16) or (bgra[i + 1].toInt() and 0xFF shl 8) or (bgra[i].toInt() and 0xFF)
    }

    /** The synthetic surface's border colour. */
    fun isGreen(x: Int, y: Int): Boolean {
        if (x !in 0 until width || y !in 0 until height) return false
        val c = rgb(x, y)
        return (c shr 16) <= 110 && (c shr 8 and 0xFF) >= 170 && (c and 0xFF) in 40..180
    }

    fun isMarker(x: Int, y: Int): Boolean {
        if (x !in 0 until width || y !in 0 until height) return false
        val c = rgb(x, y)
        return (c shr 16) >= 240 && (c shr 8 and 0xFF) <= 15 && (c and 0xFF) >= 240
    }

    /** Whether the Compose frame has exactly the size of the captured client area. */
    fun composeMatchesClient(): Boolean {
        val inside = MARKER_PX - 4 // clear of rounded window corners
        val outside = MARKER_PX + 2
        return isMarker(inside, inside) && isMarker(width - inside, height - inside) &&
            !isMarker(width - outside, height - outside)
    }

    /** Share of green pixels on the 1 px line [inset] px inside [edge] of the rectangle, away from its corners. */
    fun greenShare(edge: Edge, left: Int, top: Int, right: Int, bottom: Int, inset: Int): Double {
        val alongX = edge == Edge.Top || edge == Edge.Bottom
        val from = (if (alongX) left else top) + 8
        val until = (if (alongX) right else bottom) - 8
        val green = (from until until).count { along ->
            when (edge) {
                Edge.Left -> isGreen(left + inset, along)
                Edge.Top -> isGreen(along, top + inset)
                Edge.Right -> isGreen(right - 1 - inset, along)
                Edge.Bottom -> isGreen(along, bottom - 1 - inset)
            }
        }
        return green.toDouble() / (until - from)
    }

    /**
     * Null when a synthetic surface fills exactly this rectangle, else what is wrong. The border is 4 px wide, so the
     * line 1 px inside each edge must be green and the lines 3 px outside and 7 px inside must not.
     */
    fun borderProblem(left: Int, top: Int, right: Int, bottom: Int): String? {
        for (edge in Edge.entries) {
            val on = greenShare(edge, left, top, right, bottom, inset = 1)
            val outside = greenShare(edge, left, top, right, bottom, inset = -3)
            val inside = greenShare(edge, left, top, right, bottom, inset = 7)
            if (on < 0.9 || outside > 0.1 || inside > 0.1) {
                return "$edge edge of [$left,$top,$right,$bottom] in ${width}x$height: " +
                    "green on=%.2f outside=%.2f inside=%.2f".format(on, outside, inside)
            }
        }
        return null
    }

    fun changedPixels(other: Frame, left: Int, top: Int, right: Int, bottom: Int): Int {
        check(width == other.width && height == other.height) { "Frame sizes differ" }
        return (top until bottom step 2).sumOf { y -> (left until right step 2).count { x -> rgb(x, y) != other.rgb(x, y) } }
    }

    /**
     * Writes a PNG for diagnosis. Returns null without writing on a live Wayland desktop, where other applications'
     * windows may show through or cover the harness window.
     */
    fun save(name: String): Path? {
        if (!isWindows && System.getenv("WLR_BACKENDS") != "headless") return null
        val path = Path.of("harness/build/captures/$name.png").toAbsolutePath()
        Files.createDirectories(path.parent)
        val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        Image.makeRaster(info, bgra, width * 4).use { image ->
            Files.write(path, checkNotNull(image.encodeToData(EncodedImageFormat.PNG)).bytes)
        }
        return path
    }

    fun crop(left: Int, top: Int, right: Int, bottom: Int): Frame {
        val w = right - left
        val out = ByteArray(w * (bottom - top) * 4)
        for (y in top until bottom) {
            bgra.copyInto(out, (y - top) * w * 4, (y * width + left) * 4, (y * width + right) * 4)
        }
        return Frame(w, bottom - top, out)
    }
}

/** Captures the composited client area. Skips the check when the Linux session has no screenshot tool. */
@OptIn(UnsafeNativeHandleApi::class)
internal suspend fun DirectCompositionWindowScope.captureWindow(): Frame {
    if (isWindows) {
        Win32.isolateForCapture(nativeSurfaceHandle)
        // The first flush waits for the frame being composed, the second for the one that includes our commit.
        repeat(2) { Win32.dwmFlush() }
        return ClientCapture.capture(nativeSurfaceHandle).let { Frame(it.width, it.height, it.bgra) }
    }
    val screen = withContext(Dispatchers.IO) { Compositor.screenshot() }
    return checkNotNull(cropToMarkers(screen)) { "The screenshot does not show the harness window's corner markers" }
}

/** Captures until [problem] returns null; the last frame is saved when it never does. */
internal suspend fun DirectCompositionWindowScope.awaitPixels(
    what: String,
    timeoutMs: Long = 5_000L,
    problem: (Frame) -> String?,
): Frame {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (true) {
        val attempt = runCatching { captureWindow() }
        attempt.exceptionOrNull()?.let { if (it is SkipException) throw it }
        val issue = attempt.fold({ problem(it) ?: return it }, { it.message })
        if (System.nanoTime() > deadline) {
            val saved = attempt.getOrNull()?.save(what.replace(Regex("[^A-Za-z0-9]+"), "-"))
            error("$what: $issue (capture: $saved)")
        }
        delay(30L)
    }
}

private fun cropToMarkers(screen: Frame): Frame? {
    var left = Int.MAX_VALUE
    var top = Int.MAX_VALUE
    var right = -1
    var bottom = -1
    for (y in 0 until screen.height) {
        for (x in 0 until screen.width) {
            if (screen.isMarker(x, y)) {
                left = minOf(left, x)
                right = maxOf(right, x + 1)
                top = minOf(top, y)
                bottom = maxOf(bottom, y + 1)
            }
        }
    }
    return if (right - left <= MARKER_PX || bottom - top <= MARKER_PX) null else screen.crop(left, top, right, bottom)
}

internal fun screenShowsWindow(): Boolean = cropToMarkers(Compositor.screenshot()) != null

/** The running Wayland compositor, reached only through its own command line tools. */
internal object Compositor {
    val isSway: Boolean = !System.getenv("SWAYSOCK").isNullOrBlank()

    private val screenshotTools = listOf(
        "grim" to { file: Path -> listOf("grim", file.toString()) },
        "spectacle" to { file: Path -> listOf("spectacle", "-b", "-n", "-f", "-o", file.toString()) },
    )
    private val screenshotCommand: ((Path) -> List<String>)? by lazy {
        val probe = Files.createTempFile("harness-probe", ".png")
        screenshotTools.firstOrNull { (tool, command) -> hasTool(tool) && runs(command(probe)) }?.second
            .also { Files.deleteIfExists(probe) }
    }

    fun prepare() {
        check(!System.getenv("WAYLAND_DISPLAY").isNullOrBlank()) { "WAYLAND_DISPLAY is not set" }
        // Sway tiles by default and would override every size the harness asks for.
        // One rule per command, because a comma would end the for_window.
        if (isSway) {
            for (command in listOf("floating enable", "border none", "move position 40 40", "focus")) {
                swaymsg("for_window [app_id=\"$APP_ID\"] $command")
            }
        }
    }

    fun swaymsg(vararg args: String): String {
        val process = ProcessBuilder("swaymsg", *args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "swaymsg ${args.joinToString(" ")} failed: $output" }
        return output
    }

    fun hasTool(name: String): Boolean =
        System.getenv("PATH").orEmpty().split(':').any { it.isNotEmpty() && Files.isExecutable(Path.of(it, name)) }

    fun runs(command: List<String>): Boolean {
        val process = ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!process.waitFor(10L, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return false
        }
        return process.exitValue() == 0
    }

    fun output(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "${command.joinToString(" ")} failed" }
        return output
    }

    /** Bit 0 of `wl_seat.capabilities` is the pointer. */
    fun seatHasPointer(): Boolean = Regex("\"capabilities\"\\s*:\\s*(\\d+)").findAll(swaymsg("-t", "get_seats", "-r"))
        .any { it.groupValues[1].toInt() and 1 != 0 }

    /** Output position of the harness window's client area in logical pixels. */
    fun windowPosition(): Pair<Int, Int> {
        // The app_id follows the node's own rectangles in sway's JSON.
        val tree = swaymsg("-t", "get_tree", "-r")
        val appId = checkNotNull(Regex("\"app_id\"\\s*:\\s*\"${Regex.escape(APP_ID)}\"").find(tree)) { "Sway does not list the window" }
        val node = tree.substring(0, appId.range.first).substringAfterLast("\"type\"")
        fun rect(name: String): Pair<Int, Int> {
            val match = Regex("\"$name\"\\s*:\\s*\\{\\s*\"x\"\\s*:\\s*(-?\\d+)\\s*,\\s*\"y\"\\s*:\\s*(-?\\d+)").find(node)
            val (x, y) = checkNotNull(match) { "No $name in sway's window tree" }.destructured
            return x.toInt() to y.toInt()
        }
        val outer = rect("rect")
        val inner = rect("window_rect")
        return outer.first + inner.first to outer.second + inner.second
    }

    fun screenshot(): Frame {
        val command = screenshotCommand ?: skip("no working screenshot tool (grim or spectacle)")
        val file = Files.createTempFile("harness", ".png")
        try {
            check(runs(command(file))) { "Screenshot tool failed: ${command(file)}" }
            return decode(Files.readAllBytes(file))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun decode(png: ByteArray): Frame = Image.makeFromEncoded(png).use { image ->
        Bitmap().use { bitmap ->
            val info = ImageInfo(image.width, image.height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
            bitmap.allocPixels(info)
            check(image.readPixels(bitmap)) { "Could not decode the screenshot" }
            Frame(image.width, image.height, checkNotNull(bitmap.readPixels(info, image.width * 4)))
        }
    }
}
