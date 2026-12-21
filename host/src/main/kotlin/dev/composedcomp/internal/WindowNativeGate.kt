package dev.composedcomp.internal

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * The one gate every native call for a window goes through, from any thread (the UI thread, producers, wakes).
 * [ifLive] runs native work only while the window is live; once it's lost, failed or torn down the work is skipped
 * and the caller gets a neutral result. [close] ends the live state and waits for work already running, so no native
 * call for the window overlaps or follows it; [trip] ends it at once without waiting (from anywhere, also inside
 * [ifLive]), and [close] later waits. [release] is for destroying native resources: it runs after the end too, but
 * never alongside a [close].
 */
internal class WindowNativeGate {
    private val lock = ReentrantReadWriteLock()

    @Volatile
    var isLive: Boolean = false
        private set

    fun open() = lock.write { isLive = true }

    fun <T> ifLive(orElse: T, block: () -> T): T = lock.read { if (isLive) block() else orElse }

    fun trip() {
        isLive = false
    }

    fun close() = lock.write { isLive = false }

    fun <T> release(block: () -> T): T = lock.read { block() }
}
