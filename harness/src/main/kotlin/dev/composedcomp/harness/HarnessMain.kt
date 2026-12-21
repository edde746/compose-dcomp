package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.NativeUnderlayPlane
import dev.composedcomp.SyntheticUnderlaySurface
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.delay
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Automated Windows verification suite for compose-dcomp.
 *
 * Suites:
 * - `m1`: Milestone 1 exit criteria (launch/render/close, D3D12 Debug Layer 0 errors & 0 leaked objects,
 *         0 `java.awt` / `javax.swing` / `sun.awt` / `sun.java2d` / `java.datatransfer` classes via `-Xlog:class+load`
 *         AND `--limit-modules` without `java.desktop`, plus visual DWM capture & live input proof).
 * - `m2`: Milestone 2 exit criteria (60-step drag-resize 0 blank frames & underlay sync, VSync pacing & 0-redraw idle,
 *         device recovery, and overlay/zOrder/clip plane tests).
 * - `apply`: (Windows and Linux) global snapshot writes between frames reach their observers without a frame, real
 *         clicks reach the window under a steady write stream, and the UI thread's idle wakes
 *         ([runApplyNotificationsSuite]); `apply-1`, `apply-2`, `apply-3` run one of the three.
 * - `m3`: Milestone 3 exit criteria (full desktop features + real Win32 truth assertions, double-click, WM_SYSCHAR,
 *         WM_DPICHANGED, Dispatchers.Main, exception handler resilience, 8-thread RectManager stress, WARP fallback,
 *         and interactive --limit-modules zero-AWT proof).
 * - `m3-interactive-only`: internal subprocess target for `--limit-modules` interactive desktop feature proof.
 * - `m3-warp-preshow`: internal subprocess target for M3-4's WARP underlay presenting before its window shows.
 * - `m3-warp-preshow-close`: internal subprocess target for M3-4's WARP underlay closed before its window shows.
 * - `m3-warp-minimized-close`, `m3-warp-minimized-restore`: internal subprocess targets for M3-4's WARP underlays in a
 *   window first shown minimized.
 * - `all`: runs `m1`, `m2`, and `m3` sequentially.
 * - `linux`: the Linux Wayland suite (L1–L3).
 * - `wayland-icon-probe`: internal subprocess target for the Wayland suite's icon-size check (L3-4).
 * - `wayland-portal-probe`: internal subprocess target for the Wayland suite's Settings portal check (L3-5).
 * - `shelltheme`: (Windows and KDE Plasma, opt-in, not in `all`) `shellTheme` and `systemTheme` follow a live change
 *   of the desktop's colour preference ([runShellThemeSuite]). On Windows it changes the account's
 *   `SystemUsesLightTheme` for a moment: run it on a test machine or account. On Linux it runs in a session of its own
 *   and changes nothing of the account.
 * - `shelltheme-settings`: (Windows, opt-in) the same, with Windows' Settings app making the change through UI
 *   Automation ([runShellThemeSettingsSuite]); a test machine or account only.
 * - `shelltheme-restore`: puts back the setting a killed Windows `shelltheme` run left changed, from its journal.
 * - `shelltheme-session`: internal subprocess target for the Linux `shelltheme` run, inside its own session.
 */
fun main(args: Array<String>) {
    val isLinux = System.getProperty("os.name", "").lowercase(java.util.Locale.ROOT).contains("linux")
    val suite = args.firstOrNull() ?: if (isLinux) "linux" else "m1"
    println("=== compose-dcomp Verification Harness (os=${if (isLinux) "linux-wayland" else "windows-dcomp"}, suite=$suite) ===")
    when (suite) {
        "linux" -> runWaylandSuite()
        "apply", "apply-1", "apply-2", "apply-3" -> runApplyNotificationsSuite(suite)
        "m1" -> runMilestone1Suite()
        "m2" -> runMilestone2Suite()
        "m3" -> runMilestone3Suite()
        "m3-interactive-only" -> runM3DesktopFeaturesHardening()
        "m3-warp-preshow" -> runM3WarpPreShowProbe()
        "m3-warp-preshow-close" -> runM3WarpPreShowCloseProbe()
        "m3-warp-minimized-close" -> runM3WarpMinimizedProbe(restore = false)
        "m3-warp-minimized-restore" -> runM3WarpMinimizedProbe(restore = true)
        "wayland-icon-probe" -> runWaylandIconProbe()
        "wayland-portal-probe" -> runWaylandPortalProbe()
        "shelltheme" -> runShellThemeSuite()
        "shelltheme-settings" -> runShellThemeSettingsSuite()
        "shelltheme-restore" -> runShellThemeRestore()
        "shelltheme-session" -> runShellThemeSession()
        "all" -> {
            if (isLinux) {
                runWaylandSuite()
            } else {
                runMilestone1Suite()
                runMilestone2Suite()
                runMilestone3Suite()
            }
        }
        else -> error("Unknown suite: $suite")
    }
    println("=== HARNESS SUITE '$suite' PASSED ===")
}

internal data class ChildRunResult(
    val exitCode: Int,
    val output: String,
    val awtClasses: List<String>,
    val summary: Map<String, String>,
)

private fun parseSummary(output: String): Map<String, String> {
    val line = output.lineSequence().lastOrNull { it.startsWith("RESULT_SUMMARY ") } ?: return emptyMap()
    val map = LinkedHashMap<String, String>()
    val regex = Regex("""(\w+)=("([^"]*)"|\S+)""")
    for (m in regex.findAll(line.removePrefix("RESULT_SUMMARY "))) {
        map[m.groupValues[1]] = if (m.groupValues[3].isNotEmpty()) m.groupValues[3] else m.groupValues[2]
    }
    return map
}

internal fun runSubprocess(
    mainClass: String,
    extraJvmArgs: List<String>,
    appArgs: List<String>,
    timeoutSeconds: Long = 60L,
    stripDisplayEnv: Boolean = false,
    extraEnv: Map<String, String> = emptyMap(),
    // The command the JVM runs under (its arguments follow), e.g. a private D-Bus session.
    wrapper: List<String> = emptyList(),
    // The child's whole environment, instead of this process's with extraEnv.
    environment: Map<String, String>? = null,
): ChildRunResult {
    val isWindows = System.getProperty("os.name", "").lowercase(java.util.Locale.ROOT).contains("win")
    val javaBin = Path.of(System.getProperty("java.home"), "bin", if (isWindows) "java.exe" else "java").toString()
    val cp = System.getProperty("java.class.path")
    val nativeProp = System.getProperty("compose.dcomp.native.path")

    val cmd = mutableListOf<String>()
    cmd.addAll(wrapper)
    cmd.addAll(listOf(javaBin, "--enable-native-access=ALL-UNNAMED"))
    if (nativeProp != null) {
        cmd.add("-Dcompose.dcomp.native.path=$nativeProp")
    }
    cmd.addAll(extraJvmArgs)
    cmd.addAll(listOf("-cp", cp, mainClass))
    cmd.addAll(appArgs)

    val pb = ProcessBuilder(cmd)
    if (environment != null) pb.environment().clear()
    if (stripDisplayEnv) {
        pb.environment().remove("DISPLAY")
    }
    pb.environment().putAll(environment ?: extraEnv)
    pb.redirectErrorStream(true)
    val proc = pb.start()
    val outputBuffer = StringBuffer()
    val readerThread = Thread({
        proc.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                outputBuffer.append(line).append('\n')
            }
        }
    }, "subprocess-reader").apply {
        isDaemon = true
        start()
    }

    val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
    if (!finished) {
        killAndWait(proc)
        readerThread.join(1000L)
        error("Subprocess $mainClass timed out after ${timeoutSeconds}s.\nPartial output:\n${outputBuffer.toString().takeLast(2000)}")
    }
    readerThread.join(2000L)
    val output = outputBuffer.toString()
    val code = proc.exitValue()

    val awtRegex = Regex("""\[class,load\]\s+((?:java\.awt|javax\.swing|sun\.awt|sun\.java2d|java\.datatransfer)\.\S+)""")
    val awtClasses = output.lineSequence()
        .mapNotNull { awtRegex.find(it)?.groupValues?.get(1) }
        .distinct()
        .toList()

    return ChildRunResult(
        exitCode = code,
        output = output,
        awtClasses = awtClasses,
        summary = parseSummary(output),
    )
}

internal fun runSampleSubprocess(
    extraJvmArgs: List<String>,
    appArgs: List<String>,
): ChildRunResult = runSubprocess("dev.composedcomp.sample.SampleAppKt", extraJvmArgs, appArgs)

@OptIn(UnsafeNativeHandleApi::class)
private fun runMilestone1Suite() {
    // Test 1A: Full JDK with -Xlog:class+load + D3D12 Debug Layer + Live Object Leak Check
    println("[M1-1] Running SampleApp with D3D12 Debug Layer + -Xlog:class+load (35 frames)...")
    val r1 = runSampleSubprocess(
        extraJvmArgs = listOf("-Xlog:class+load"),
        appArgs = listOf("--debug-layer", "--auto-exit-frames", "35"),
    )
    val summaryLine = r1.output.lineSequence().lastOrNull { it.startsWith("RESULT_SUMMARY ") }
    println("  exitCode=${r1.exitCode} summary=$summaryLine")
    val d3dLines = r1.output.lineSequence().filter { it.contains("[dcomp_host]") }.toList()
    val grouped = d3dLines.groupBy { line ->
        Regex("""\[dcomp_host\]\[[^\]]+\](?:\[id=\d+\])?""").find(line)?.value ?: line.take(60)
    }
    if (grouped.isNotEmpty()) {
        println("  native diagnostics summary (${d3dLines.size} total lines, ${grouped.size} unique categories):")
        for ((k, list) in grouped) {
            println("    $k x${list.size} -> ${list.first()}")
        }
    }
    println("  desktop/AWT/Java2D/Swing/Datatransfer classes loaded: ${r1.awtClasses.size}")

    check(r1.exitCode == 0) { "M1-1 failed: non-zero exit code ${r1.exitCode}\n${r1.output.takeLast(3000)}" }
    val presents = r1.summary["composePresents"]?.toLongOrNull() ?: 0L
    val underlayPresents = r1.summary["underlayPresents"]?.toLongOrNull() ?: 0L
    val debugErrors = r1.summary["debugErrors"]?.toIntOrNull() ?: -1
    val liveObjects = r1.summary["liveObjects"]?.toIntOrNull() ?: -1
    val debugActive = r1.summary["debugLayerActive"] == "true"
    val dxgiDebug = r1.summary["dxgiDebug"] == "true"

    check(debugActive) { "M1-1 failed: D3D12 Debug Layer did not activate (install Windows Graphics Tools!)" }
    check(dxgiDebug) { "M1-1 failed: DXGI Debug interface unavailable (live-object leak check would be a no-op!)" }
    check(presents >= 35L) { "M1-1 failed: expected >= 35 Compose presents, got $presents" }
    check(underlayPresents >= 1L) { "M1-1 failed: expected >= 1 underlay presents, got $underlayPresents" }
    check(debugErrors == 0) { "M1-1 failed: D3D12 Debug Layer reported $debugErrors errors!" }
    check(liveObjects == 0) { "M1-1 failed: DXGI/D3D12 reported $liveObjects leaked live objects!" }
    check(r1.awtClasses.isEmpty()) {
        "M1-1 failed: ${r1.awtClasses.size} AWT/Swing/Java2D classes loaded: ${r1.awtClasses.take(20)}"
    }
    println("  PASS: composePresents=$presents, underlayPresents=$underlayPresents, debugActive=true, dxgiDebug=true, debugErrors=0, liveObjects=0, awtClasses=0")

    // Test 1B: Hard module-graph proof: exclude java.desktop and java.datatransfer completely via --limit-modules!
    println("[M1-2] Running SampleApp with --limit-modules java.base,java.logging,jdk.unsupported (NO java.desktop module)...")
    val r2 = runSampleSubprocess(
        extraJvmArgs = listOf("--limit-modules", "java.base,java.logging,jdk.unsupported"),
        appArgs = listOf("--debug-layer", "--auto-exit-frames", "20"),
    )
    val summary2 = r2.output.lineSequence().lastOrNull { it.startsWith("RESULT_SUMMARY ") }
    println("  exitCode=${r2.exitCode} summary=$summary2")
    check(r2.exitCode == 0) { "M1-2 failed under --limit-modules without java.desktop:\n${r2.output.takeLast(3000)}" }
    val presents2 = r2.summary["composePresents"]?.toLongOrNull() ?: 0L
    val debugErrors2 = r2.summary["debugErrors"]?.toIntOrNull() ?: -1
    val liveObjects2 = r2.summary["liveObjects"]?.toIntOrNull() ?: -1
    check(presents2 >= 20L) { "M1-2 failed: expected >= 20 presents, got $presents2" }
    check(debugErrors2 == 0) { "M1-2 failed: debugErrors=$debugErrors2" }
    check(liveObjects2 == 0) { "M1-2 failed: liveObjects=$liveObjects2" }
    println("  PASS: ran cleanly with java.desktop & java.datatransfer excluded from the JVM!")

    // Test 1C: Visual DWM frame capture + interactive Win32 mouse click & keyboard input proof
    println("[M1-3] Running live interactive DWM capture + Win32 click/key verification...")
    val clicks = AtomicInteger(0)
    val keysReceived = AtomicInteger(0)
    val buttonRectRef = AtomicReference<Rect?>(null)
    val underlayRectRef = AtomicReference<Rect?>(null)
    val capturedFrameRef = AtomicReference<CapturedFrame?>(null)
    val winState = DirectCompositionWindowState(
        initialTitle = "compose-dcomp M1 Visual & Input Verification",
        initialDarkTitleBar = true,
    )

    val runRes = runDirectCompositionWindow(
        state = winState,
        config = DirectCompositionConfig(
            title = winState.title,
            widthDp = 960,
            heightDp = 600,
            x = 80,
            y = 80,
            darkTitleBar = true,
            enableDebugLayer = true,
            vsync = true,
        ),
        onCloseRequest = { winState.close() },
    ) {
        var clickCount by remember { mutableIntStateOf(0) }
        var keyCount by remember { mutableIntStateOf(0) }
        var planeState by remember { mutableStateOf<CompositionPlane?>(null) }
        val synthRef = remember { AtomicReference<SyntheticUnderlaySurface?>(null) }

        DisposableEffect(Unit) {
            val plane = createPlane(CompositionPlaneLayer.Underlay, zOrder = 0)
            val synth = createSyntheticUnderlay(480, 360)
            plane.attachDxgiSwapChain(synth.swapChainHandle)
            synth.renderFrame(0.6f)
            synthRef.set(synth)
            planeState = plane
            onDispose {
                planeState = null
                synthRef.getAndSet(null)?.close()
                plane.close()
            }
        }

        LaunchedEffect(Unit) {
            try {
                Win32TestBridge.setForeground(hwnd)
                delay(180L)
                synthRef.get()?.renderFrame(1.2f)
                delay(80L)

                val cap = Win32TestBridge.captureClient(hwnd)
                capturedFrameRef.set(cap)
                if (cap != null) {
                    PngWriter.writeBgraPng(Win32TestBridge.capturesDir.resolve("m1_capture.png"), cap.bgra, cap.width, cap.height)
                }

                val btn = buttonRectRef.get()
                if (btn != null) {
                    val cx = ((btn.left + btn.right) * 0.5f).roundToInt()
                    val cy = ((btn.top + btn.bottom) * 0.5f).roundToInt()
                    Win32TestBridge.postClick(hwnd, cx, cy)
                }
                Win32TestBridge.postKeyTap(hwnd, 0x41 /* 'A' */)
                delay(150L)
            } finally {
                windowState.close()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown) {
                        keyCount++
                        keysReceived.incrementAndGet()
                    }
                    false
                }
                .background(Brush.verticalGradient(listOf(Color(0xF0121826), Color(0xF01D283E))))
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1.3f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .border(2.dp, Color(0xFF4FC3F7), RoundedCornerShape(10.dp))
                ) {
                    planeState?.let { p ->
                        NativeUnderlayPlane(
                            plane = p,
                            modifier = Modifier.fillMaxSize(),
                            punchTransparentHole = true,
                            onBoundsPxChanged = { r ->
                                underlayRectRef.set(r)
                                synthRef.get()?.resize(r.width.roundToInt().coerceAtLeast(1), r.height.roundToInt().coerceAtLeast(1))
                            },
                        )
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(14.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xB00B101C))
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        BasicText(
                            text = "2-Plane Hardware DirectComposition OSD",
                            style = TextStyle(color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xE8172033))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BasicText(
                        text = "Milestone 1 Interactive Proof",
                        style = TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF7C4DFF))
                            .clickable {
                                clickCount++
                                clicks.incrementAndGet()
                            }
                            .onGloballyPositioned { coords ->
                                buttonRectRef.set(coords.boundsInWindow())
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "Interactive Button (Clicks: $clickCount, Keys: $keyCount)",
                            style = TextStyle(color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }
        }
    }

    val cap = checkNotNull(capturedFrameRef.get()) { "M1-3 failed: DWM client capture returned null" }
    check(!cap.isUniformWhiteOrBlank()) { "M1-3 failed: captured frame (${cap.width}x${cap.height}) was blank/uniform!" }
    val uRect = checkNotNull(underlayRectRef.get()) { "M1-3 failed: underlay bounds never reported" }
    val greenHits = cap.countGreenBorderPixels(
        uRect.left.roundToInt(),
        uRect.top.roundToInt(),
        uRect.right.roundToInt(),
        uRect.bottom.roundToInt(),
    )
    println(
        "  capture=${cap.width}x${cap.height}, blank=${cap.isUniformWhiteOrBlank()}, " +
            "underlayGreenBorderPixels=$greenHits, clicks=${clicks.get()}, keys=${keysReceived.get()}, " +
            "debugActive=${runRes.debugLayerActive}, debugErrors=${runRes.debugErrorCount}, liveObjects=${runRes.liveObjectCount}"
    )
    check(runRes.debugLayerActive && runRes.dxgiDebugAvailable) { "M1-3 failed: Debug Layer or DXGI Debug not active" }
    check(greenHits >= 50) { "M1-3 failed: expected synthetic underlay green border pixels >= 50, got $greenHits" }
    check(clicks.get() >= 1) { "M1-3 failed: injected Win32 click did not reach Compose button (clicks=${clicks.get()})" }
    check(keysReceived.get() >= 1) { "M1-3 failed: injected Win32 key did not reach Compose (keys=${keysReceived.get()})" }
    check(runRes.debugErrorCount == 0) { "M1-3 failed: debugErrorCount=${runRes.debugErrorCount}" }
    check(runRes.liveObjectCount == 0) { "M1-3 failed: liveObjectCount=${runRes.liveObjectCount}" }
    println("  PASS: DWM visual capture verified (Compose + underlay), Win32 click & key verified, 0 D3D12 errors, 0 leaks!")
}
