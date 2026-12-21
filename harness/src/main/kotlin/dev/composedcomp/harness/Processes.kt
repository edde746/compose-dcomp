package dev.composedcomp.harness

import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class CommandResult(val exitCode: Int, val output: String)

/**
 * Runs [command] to its end within [timeoutSeconds]: its output (stdout and stderr) goes to a file, so a child that
 * keeps its output open can't hold the wait, and one still running at the deadline is killed, and waited for, before
 * this throws.
 */
internal fun runCommand(
    command: List<String>,
    timeoutSeconds: Long,
    environment: Map<String, String> = emptyMap(),
): CommandResult {
    val log = Files.createTempFile("compose-dcomp-command", ".log")
    try {
        val pb = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile())
        pb.environment().putAll(environment)
        val process = pb.start()
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            killAndWait(process)
            error("${command.first()} didn't end within ${timeoutSeconds}s and was killed; its output:\n${Files.readString(log).takeLast(2000)}")
        }
        return CommandResult(process.exitValue(), Files.readString(log))
    } finally {
        Files.deleteIfExists(log)
    }
}

/**
 * Kills [process] and its descendants, and waits, up to 10 s, until each of them is gone: so whatever runs after (a
 * restore, a session directory's removal) doesn't race a descendant that is still ending.
 */
internal fun killAndWait(process: Process) {
    val tree = process.descendants().toList() + process.toHandle()
    tree.forEach { it.destroyForcibly() }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)
    val alive = tree.filter { handle ->
        runCatching { handle.onExit().get((deadline - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS) }
        handle.isAlive
    }
    check(alive.isEmpty()) { "pid ${alive.joinToString { it.pid().toString() }} of ${process.pid()}'s tree outlived SIGKILL by 10s" }
}

/**
 * A child process driven line by line: [send] writes a line to its stdin; [expect] waits, up to a deadline, for the next
 * line of its stdout that starts with a prefix. Its stdout is drained by a thread of its own as it comes.
 */
internal class LineProcess(command: List<String>, environment: Map<String, String> = emptyMap()) : AutoCloseable {
    private val process: Process
    private val lines = LinkedBlockingQueue<String>()
    private val name = command.first().substringAfterLast('/')

    init {
        val pb = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT)
        pb.environment().putAll(environment)
        process = pb.start()
        Thread({
            process.inputStream.bufferedReader().forEachLine { lines.put(it) }
            lines.put(EOF)
        }, "$name-stdout").apply { isDaemon = true }.start()
    }

    val pid: Long get() = process.pid()

    fun send(line: String) {
        process.outputStream.write("$line\n".toByteArray())
        process.outputStream.flush()
    }

    fun expect(prefix: String, timeoutMs: Long = 10_000L): String {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val left = deadline - System.nanoTime()
            // Checked first: lines that keep coming, none of them the one wanted, can't run it past its deadline.
            check(left > 0L) { "$name printed no '$prefix' line within ${timeoutMs}ms" }
            val line = lines.poll(left, TimeUnit.NANOSECONDS)
                ?: error("$name printed no '$prefix' line within ${timeoutMs}ms")
            check(line != EOF) { "$name closed its output (${exitOf()}) before printing '$prefix'" }
            if (line.startsWith(prefix)) return line
        }
    }

    /** How the process ended, waiting a second for it: a child can close its stdout and run on. */
    private fun exitOf(): String = if (process.waitFor(1L, TimeUnit.SECONDS)) "exit ${process.exitValue()}" else "still running"

    /** Sends [line] and returns the reply line starting with [replyPrefix]. */
    fun command(line: String, replyPrefix: String, timeoutMs: Long = 10_000L): String {
        send(line)
        return expect(replyPrefix, timeoutMs)
    }

    override fun close() {
        if (process.isAlive) killAndWait(process)
    }

    private companion object {
        const val EOF = "\u0000eof"
    }
}
