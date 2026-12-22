package dev.composedcomp.harness

import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.WindowIconSize
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path

private const val MARK = "ICON_PROBE_MARK"

internal fun solidIcon(width: Int, height: Int, shade: Int) =
    ByteArray(width * height * 4) { if (it % 4 == 3) 0xFF.toByte() else shade.toByte() }

/** [bufferSide] is the side of the new icon's square buffer, or 0 when the call must send nothing. */
private class IconStep(
    val label: String,
    val bufferSide: Int,
    val destroysOld: Boolean,
    val set: (DirectCompositionWindowState) -> Unit,
)

private val iconSteps = listOf(
    IconStep("three-argument", 32, destroysOld = false) { it.setIconBgra(solidIcon(32, 32, 0x40), 32, 32) },
    IconStep("small", 0, destroysOld = false) { it.setIconBgra(solidIcon(16, 16, 0x80), 16, 16, WindowIconSize.Small) },
    IconStep("big", 32, destroysOld = true) { it.setIconBgra(solidIcon(32, 32, 0xC0), 32, 32, WindowIconSize.Big) },
    // xdg_toplevel_icon_v1 takes only square buffers, so this one is padded.
    IconStep("both", 48, destroysOld = true) { it.setIconBgra(solidIcon(48, 32, 0xE0), 48, 32, WindowIconSize.Both) },
)

/** `probe-icons`, [waylandIconSizes]'s child: sets the icon once per step, each followed by a marker line on stderr. */
internal fun runWaylandIconProbe() {
    harnessWindow(config = harnessConfig(widthDp = 320, heightDp = 240)) {
        awaitShown()
        delay(300L)
        System.err.println("$MARK begin")
        for (step in iconSteps) {
            step.set(windowState)
            delay(150L)
            System.err.println("$MARK ${step.label}")
        }
    }
}

/**
 * `setIconBgra`'s sizes on a Wayland toplevel, read from the requests a child JVM sends (`WAYLAND_DEBUG=client`). A
 * library built with the icon protocol must bind it wherever the compositor offers it; unbound, no call may send
 * anything.
 */
internal fun waylandIconSizes() {
    if (isWindows) skip("Wayland only")
    val child = runHarnessChild("probe-icons", timeoutSeconds = 60L) { it["WAYLAND_DEBUG"] = "client" }
    child.requireSuccess()
    val trace = child.output

    val id = """[@#]\d+"""
    val offered = Regex("""wl_registry$id\.global\(\d+, "xdg_toplevel_icon_manager_v1", \d+\)""").containsMatchIn(trace)
    val bound = Regex("""wl_registry$id\.bind\(\d+, "xdg_toplevel_icon_manager_v1", \d+, """).containsMatchIn(trace)
    val built = nativeLibraryNames("xdg_toplevel_icon_manager_v1")
    check(bound == (offered && built)) { "xdg_toplevel_icon_manager_v1: offered=$offered, built in=$built, bound=$bound" }

    val marker = Regex("""$MARK (\S+)""")
    val requests = LinkedHashMap<String, List<String>>()
    var lines = mutableListOf<String>()
    for (line in trace.lineSequence()) {
        val label = marker.find(line)?.groupValues?.get(1)
        if (label == null) {
            lines += line
        } else {
            if (label != "begin") requests[label] = lines
            lines = mutableListOf()
        }
    }
    check(requests.keys.toList() == iconSteps.map { it.label }) { "The probe's markers were ${requests.keys}" }

    for (step in iconSteps) {
        val sent = requests.getValue(step.label)
        fun count(request: String) = Regex(request).let { r -> sent.count(r::containsMatchIn) }
        val buffer = sent.firstNotNullOfOrNull {
            Regex("""xdg_toplevel_icon_v1$id\.add_buffer\(wl_buffer($id), """).find(it)?.groupValues?.get(1)
        }
        val size = buffer?.let { b ->
            val made = Regex("""create_buffer\(new id wl_buffer${Regex.escape(b)}, \d+, (\d+), (\d+), """)
            sent.firstNotNullOfOrNull { made.find(it) }?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
        }
        val actual = listOf(
            count("""xdg_toplevel_icon_manager_v1$id\.create_icon\("""),
            count("""xdg_toplevel_icon_manager_v1$id\.set_icon\("""),
            count("""xdg_toplevel_icon_v1$id\.destroy\(\)"""),
        )
        val replaces = bound && step.bufferSide > 0
        val expected = if (replaces) listOf(1, 1, if (step.destroysOld) 1 else 0) else listOf(0, 0, 0)
        val expectedSize = if (replaces) step.bufferSide to step.bufferSide else null
        println("  ${step.label}: create, set, destroy = $actual, buffer $size")
        check(actual == expected && size == expectedSize) {
            "'${step.label}' sent create, set, destroy = $actual with buffer $size; expected $expected with $expectedSize"
        }
    }
    if (!bound) skip("no icon protocol (offered=$offered, built in=$built); only checked that nothing is sent")
}

/** A Wayland interface's name is in the library's binary only when support for it is built in. */
private fun nativeLibraryNames(name: String): Boolean {
    val library = Path.of(checkNotNull(System.getProperty("compose.dcomp.native.path")) { "compose.dcomp.native.path is unset" })
    return String(Files.readAllBytes(library), Charsets.ISO_8859_1).contains(name)
}
