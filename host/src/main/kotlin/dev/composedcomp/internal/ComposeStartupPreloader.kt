package dev.composedcomp.internal

import org.jetbrains.skia.FontMgr
import org.jetbrains.skiko.Library
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Overlaps three independent cold-start costs across CPU cores alongside native
 * `dcomp_prewarm_d3d12_async()`:
 *
 * 1. `org.jetbrains.skiko.Library.load()` (~63-105 ms).
 * 2. `org.jetbrains.skia.FontMgr.default` (~88 ms DirectWrite `DWriteCreateFactory` +
 *    `GetSystemFontCollection`, otherwise triggered lazily on Frame 0 text layout).
 * 3. Parallel `Class.forName(name, initialize = false)` across HotSpot's parallel-capable
 *    `AppClassLoader` for the ~2,100 pure zero-AWT Compose/Skiko/Coroutines framework classes
 *    (cutting ~100-190 ms off non-AOT startup without executing any `<clinit>`).
 *
 * All worker threads are short-lived daemons that exit immediately after completing their slice.
 */
internal object ComposeStartupPreloader {
    private const val CLASS_LIST_RESOURCE = "/dev/composedcomp/startup-classes.txt"

    private val started = AtomicBoolean(false)
    private val skikoDone = CountDownLatch(1)

    @Volatile
    private var skikoError: Throwable? = null

    fun startAsync() {
        if (!started.compareAndSet(false, true)) {
            return
        }

        // Thread 1: Load Skiko native DLL + warm DirectWrite FontMgr singleton (~150-190 ms total)
        Thread({
            try {
                Library.load()
                // Force DirectWrite system font collection initialization off the Frame 0 critical path
                FontMgr.default
            } catch (t: Throwable) {
                skikoError = t
            } finally {
                skikoDone.countDown()
            }
        }, "compose-dcomp-skiko-prewarm").apply {
            isDaemon = true
            start()
        }

        // Thread 2 -> fan-out: Parallel framework class loading (no <clinit>, opt-out via system property)
        if (System.getProperty("compose.dcomp.preloadClasses", "true").equals("false", ignoreCase = true)) {
            return
        }

        Thread({
            val stream = ComposeStartupPreloader::class.java.getResourceAsStream(CLASS_LIST_RESOURCE) ?: return@Thread
            val classNames = try {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                    val list = ArrayList<String>(2200)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isNotEmpty()) list.add(line)
                    }
                    list
                }
            } catch (_: Throwable) {
                return@Thread
            }
            if (classNames.isEmpty()) return@Thread

            val workers = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
            val cl = ComposeStartupPreloader::class.java.classLoader
            val chunk = ((classNames.size + workers - 1) / workers).coerceAtLeast(1)

            // Spawn workers 1..N-1 and run slice 0 on this thread
            var start = chunk
            var workerIdx = 1
            while (start < classNames.size) {
                val from = start
                val to = (start + chunk).coerceAtMost(classNames.size)
                val idx = workerIdx++
                Thread({
                    preloadRange(classNames, from, to, cl)
                }, "compose-dcomp-cls-preload-$idx").apply {
                    isDaemon = true
                    start()
                }
                start = to
            }
            preloadRange(classNames, 0, chunk.coerceAtMost(classNames.size), cl)
        }, "compose-dcomp-cls-preload-0").apply {
            isDaemon = true
            start()
        }
    }

    private fun preloadRange(names: List<String>, from: Int, to: Int, cl: ClassLoader) {
        for (i in from until to) {
            try {
                Class.forName(names[i], false, cl)
            } catch (_: Throwable) {
                // Best-effort preload; ignore optional/version-specific classes
            }
        }
    }

    /**
     * Ensures Skiko native library and DirectWrite FontMgr warmup finished before creating
     * Skia's `DirectContext`.
     */
    fun awaitSkikoReady() {
        if (started.get()) {
            try {
                skikoDone.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            skikoError?.let { throw it }
        } else {
            Library.load()
        }
    }
}
