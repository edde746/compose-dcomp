package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.WindowSystemTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val FAKE_PORTAL_PROPERTY = "compose.dcomp.portal.fake"
private const val BUS_PID_PROPERTY = "compose.dcomp.portal.busPid"
private const val EXPIRY_PROPERTY = "compose.dcomp.portal.expiry"
// libdbus's default reply deadline (DBUS_TIMEOUT_USE_DEFAULT), which the library's portal reads use.
private const val REPLY_DEADLINE_MS = 25_000L
// wl_portal.cpp's kColorReadRetryDelayMs: the pause before a colour read that got no reply is sent again.
private const val RETRY_DELAY_MS = 2000L

/**
 * The Settings portal, against a stand-in on a private session bus: a child JVM runs [runWaylandPortalProbe]
 * with `DBUS_SESSION_BUS_ADDRESS` set to a `dbus-daemon` of this check's own, where `wl_fake_portal` (built beside the
 * native library from native/tests/wl_fake_portal.cpp) plays a version-1 portal: `Read` and `SettingChanged` only, as
 * xdg-desktop-portal 1.14 and earlier have, so `ReadOne` answers UnknownMethod. The no-reply check has a child of its
 * own: the fake answers reads with NoReply (what libdbus delivers when a reply's deadline passes), and holds one read past
 * the real [REPLY_DEADLINE_MS].
 */
internal val portalSuite = listOf(
    HarnessTest("the colour scheme of a version-1 portal, coalesced reads and a stalled bus") { portalProbe(expiry = false) },
    HarnessTest("colour reads that get no reply are retried once") { portalProbe(expiry = true) },
)

private fun portalProbe(expiry: Boolean) {
    if (isWindows) skip("Wayland only")
    if (!Compositor.hasTool("dbus-daemon")) skip("dbus-daemon is not installed")
    val native = Path.of(checkNotNull(System.getProperty("compose.dcomp.native.path")) { "compose.dcomp.native.path is unset" })
    val fake = native.resolveSibling("wl_fake_portal")
    check(Files.isExecutable(fake)) { "$fake is missing; scripts/build_native_linux.sh builds it" }
    LineProcess(listOf("dbus-daemon", "--session", "--nofork", "--print-address=1")).use { bus ->
        val address = bus.expect("unix:")
        try {
            val r = runHarnessChild(
                "probe-portal",
                timeoutSeconds = 120L,
                jvmArgs = listOf("-D$FAKE_PORTAL_PROPERTY=$fake", "-D$BUS_PID_PROPERTY=${bus.pid}", "-D$EXPIRY_PROPERTY=$expiry"),
            ) { it["DBUS_SESSION_BUS_ADDRESS"] = address }
            r.output.lineSequence().filter { it.startsWith("[portal]") }.forEach { println("  $it") }
            r.requireSuccess()
        } finally {
            // A probe that died mid-stall leaves the bus stopped: let it run so it can be ended.
            signalBus(bus.pid, "CONT")
        }
    }
}

private fun signalBus(pid: Long, signal: String) {
    val r = runCommand(listOf("kill", "-$signal", pid.toString()), timeoutSeconds = 10L)
    check(r.exitCode == 0) { "kill -$signal $pid failed: ${r.output}" }
}

/** `probe-portal`: [portalProbe]'s child, on the private bus, driving `wl_fake_portal`. */
internal fun runWaylandPortalProbe() {
    val busPid = checkNotNull(System.getProperty(BUS_PID_PROPERTY)).toLong()
    val expiry = System.getProperty(EXPIRY_PROPERTY).toBoolean()
    LineProcess(listOf(checkNotNull(System.getProperty(FAKE_PORTAL_PROPERTY)), "1")).use { portal ->
        portal.expect("ready")
        val state = DirectCompositionWindowState(initialTitle = "compose-dcomp portal v1")
        val frames = AtomicLong()
        val seen = Collections.synchronizedList(mutableListOf<WindowSystemTheme>())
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
        suspend fun sleepUntil(nanos: Long) = delay(TimeUnit.NANOSECONDS.toMillis(nanos - System.nanoTime()).coerceAtLeast(0L))
        // Until the fake has the read a change sends: the time it got it.
        suspend fun readSent(what: String, reads: Int): Long {
            until(what) { counts().first == reads }
            return System.nanoTime()
        }
        fun msAfter(t: Long, ms: Long) = t + TimeUnit.MILLISECONDS.toNanos(ms)
        harnessWindow(state = state, config = harnessConfig(widthDp = 320, heightDp = 240), content = {
            Box(Modifier.fillMaxSize().background(Color(0xFF304050)))
            LaunchedEffect(Unit) { while (true) withFrameNanos { frames.incrementAndGet() } }
            LaunchedEffect(Unit) { snapshotFlow { state.systemTheme }.collect { seen.add(it) } }
        }) {
            // Each part runs whatever the one before found, so a run shows every part that fails.
            val failures = mutableListOf<String>()
            suspend fun part(name: String, block: suspend () -> Unit) {
                try {
                    block()
                } catch (e: Throwable) {
                    failures.add("$name: ${e.message ?: e}")
                    println("[portal] $name FAILED: ${e.message ?: e}")
                }
            }
            if (expiry) part("no reply") {
                until("the initial read (colour-scheme 1)") { themes(WindowSystemTheme.Dark) }
                // A read answered with NoReply: one more read, RETRY_DELAY_MS later, brings the change.
                var base = counts().first
                fake("noreply")
                fake("set 2")
                var sent = readSent("the read for SettingChanged 2", base + 1)
                sleepUntil(msAfter(sent, 500L))
                check(counts().first == base + 1 && themes(WindowSystemTheme.Dark)) {
                    "just after NoReply: ${counts().first - base} reads, systemTheme ${state.systemTheme}; want 1 read, Dark (no retry yet)"
                }
                fake("drop")
                until("the retry's answer (2)", timeoutMs = RETRY_DELAY_MS + 3000L) { themes(WindowSystemTheme.Light) }
                val recoveredMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent)
                check(counts().first == base + 2) { "a read with no reply and its retry sent ${counts().first - base} reads; want 2" }
                println("[portal] no reply: the read for SettingChanged 2 got NoReply; one more read -> systemTheme=${state.systemTheme}, shellTheme=${state.shellTheme} ${recoveredMs}ms after the first was sent, 2 reads")

                // A change while the retry waits for its time reads at once, and the retry isn't sent.
                base = counts().first
                fake("noreply")
                fake("set 1")
                sent = readSent("the read for SettingChanged 1", base + 1)
                sleepUntil(msAfter(sent, 500L))
                fake("drop")
                fake("set 1")
                until("SettingChanged 1 again while a retry waits") { themes(WindowSystemTheme.Dark) }
                sleepUntil(msAfter(sent, RETRY_DELAY_MS + 1000L))
                check(counts().first == base + 2) { "a change while a retry waited, then the retry's time: ${counts().first - base} reads; want 2 (the retry superseded)" }
                println("[portal] superseded: a change while the retry waited read at once -> systemTheme=${state.systemTheme}; the retry wasn't sent (2 reads)")

                // The retry is the only one: when it gets no reply either, nothing more is sent until a change.
                base = counts().first
                fake("noreply")
                fake("set 2")
                sent = readSent("the read for SettingChanged 2", base + 1)
                sleepUntil(msAfter(sent, 2 * RETRY_DELAY_MS + 500L))
                val bounded = counts().first - base
                check(bounded == 2) { "a read and its retry with no reply: $bounded reads; want 2 (one retry)" }
                check(themes(WindowSystemTheme.Dark)) { "systemTheme ${state.systemTheme} with no read answered" }
                fake("drop")
                fake("set 2")
                until("the next change (2)") { themes(WindowSystemTheme.Light) }
                println("[portal] bounded: a retry with no reply wasn't retried ($bounded reads in ${2 * RETRY_DELAY_MS + 500L}ms); the next change -> systemTheme=${state.systemTheme}")

                // A change while the retry is out: the retry's (older) answer is dropped for a fresh read.
                base = counts().first
                fake("noreply")
                fake("set 1")
                sent = readSent("the read for SettingChanged 1", base + 1)
                sleepUntil(msAfter(sent, 500L))
                fake("hold")
                readSent("the retry", base + 2)
                seen.clear()
                fake("set 2")
                fake("release")
                until("the fresh read after the held retry") { counts() == (base + 3 to 0) }
                delay(300L)
                check(themes(WindowSystemTheme.Light) && WindowSystemTheme.Dark !in seen) {
                    "a change while the retry was out, then the retry answered 1: systemTheme ${state.systemTheme}, seen $seen; want Light throughout"
                }
                println("[portal] retry out: a change while the retry was held -> its answer (1) dropped, a fresh read -> systemTheme=${state.systemTheme} throughout (3 reads)")

                // libdbus's own deadline: a read held past it is retried once, and the retry's answer lands.
                base = counts().first
                fake("hold")
                fake("set 1")
                sent = readSent("the read for SettingChanged 1", base + 1)
                sleepUntil(msAfter(sent, REPLY_DEADLINE_MS + 500L))
                check(counts().first == base + 1 && themes(WindowSystemTheme.Light)) {
                    "just after the ${REPLY_DEADLINE_MS}ms deadline: ${counts().first - base} reads, systemTheme ${state.systemTheme}; want 1 read, Light"
                }
                fake("drop")
                until("the retry after the deadline (1)", timeoutMs = RETRY_DELAY_MS + 3000L) { themes(WindowSystemTheme.Dark) }
                check(counts().first == base + 2) { "a read past its deadline and its retry sent ${counts().first - base} reads; want 2" }
                println("[portal] deadline: a read held past libdbus's ${REPLY_DEADLINE_MS}ms deadline was retried once -> systemTheme=${state.systemTheme} ${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent)}ms after it was sent")

                // The portal's own error is its answer: not read again.
                base = counts().first
                fake("fail")
                fake("set 2")
                sent = readSent("the read for SettingChanged 2", base + 1)
                sleepUntil(msAfter(sent, RETRY_DELAY_MS + 1000L))
                val errored = counts().first - base
                fake("drop")
                check(errored == 1) { "a read answered with NotFound: $errored reads; want 1 (no retry)" }
                println("[portal] portal error: a read answered with NotFound wasn't sent again (1 read), systemTheme=${state.systemTheme}")
            }

            if (!expiry) part("v1 initial read") {
                // A v1 portal answers ReadOne with UnknownMethod: the initial scheme must come from Read.
                until("the initial read (colour-scheme 1)") { themes(WindowSystemTheme.Dark) }
                println("[portal] initial: colour-scheme 1 -> systemTheme=${state.systemTheme}, shellTheme=${state.shellTheme}")
                for ((value, want) in listOf(2 to WindowSystemTheme.Light, 1 to WindowSystemTheme.Dark)) {
                    fake("set $value")
                    until("SettingChanged to $value") { themes(want) }
                    println("[portal] live: SettingChanged $value -> systemTheme=${state.systemTheme}, shellTheme=${state.shellTheme}")
                }
            }

            if (!expiry) part("coalescing") {
                // Changes while a read is out: no second read until it answers, and its (older) answer is dropped.
                fake("release")
                fake("set 1")
                delay(500L)
                val (base, _) = counts()
                fake("hold")
                seen.clear()
                fake("set 2")
                until("the read for SettingChanged 2") { counts().first == base + 1 }
                for (value in listOf(1, 2, 1)) fake("set $value")
                delay(500L)
                val (outReads, held) = counts()
                check(outReads == base + 1 && held == 1) { "changes while a read was out sent ${outReads - base} reads, $held unanswered; want 1, 1" }
                fake("release")
                until("the read after the stale one") { counts() == (base + 2 to 0) }
                delay(300L)
                check(themes(WindowSystemTheme.Dark) && WindowSystemTheme.Light !in seen) {
                    "after 2, 1, 2, 1 with the first read answered last: systemTheme ${state.systemTheme}, seen $seen; want Dark throughout"
                }
                println("[portal] coalesced: SettingChanged 2, 1, 2, 1 with the first read held -> 2 reads, the held one's 2 dropped, systemTheme=${state.systemTheme} throughout")
            }

            if (!expiry) part("stalled bus") {
                // The bus stops: a burst of changes, then the daemon SIGSTOPped while the portal holds the read.
                fake("release")
                delay(500L)
                val base = counts().first
                fake("hold")
                withContext(Dispatchers.IO) { portal.command("burst 20000 2", "ok", timeoutMs = 60_000L) }
                signalBus(busPid, "STOP")
                val stallEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L)
                // Resumed from a thread of its own, so a window thread the stall holds can't keep it stopped.
                val resume = Thread {
                    Thread.sleep(2000L)
                    signalBus(busPid, "CONT")
                }.apply { start() }
                val framesBefore = frames.get()
                var maxGapMs = 0L
                while (System.nanoTime() < stallEnd) {
                    val t = System.nanoTime()
                    delay(10L)
                    maxGapMs = maxOf(maxGapMs, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t))
                }
                withContext(Dispatchers.IO) { resume.join() }
                val stallFrames = frames.get() - framesBefore
                println("[portal] stalled: 20000 SettingChanged, the bus stopped 2 s with the read unanswered -> $stallFrames frames, the UI thread's longest wait ${maxGapMs}ms")
                check(stallFrames >= 30L) { "only $stallFrames frames in the 2 s the bus was stopped" }
                check(maxGapMs < 250L) { "the UI thread was held ${maxGapMs}ms while the bus was stopped" }
                fake("release")
                until("the scheme after the burst (2)") { themes(WindowSystemTheme.Light) }
                val reads = counts().first - base
                check(reads in 1..2) { "20000 changes sent $reads reads; want at most 2" }
                println("[portal] after the stall: $reads reads for 20000 changes -> systemTheme=${state.systemTheme}, shellTheme=${state.shellTheme}")
            }
            check(failures.isEmpty()) { failures.joinToString("; ") }
        }
    }
}
