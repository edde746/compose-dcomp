package dev.composedcomp.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiWindowMutationQueueTest {
    private val log = mutableListOf<String>()
    private var onUiThread = true
    private var idle = true
    private var closed = false
    private var wakes = 0
    private var beforeEach = {}
    private val errors = mutableListOf<Throwable>()

    private val queue = UiWindowMutationQueue(
        isOnUiThread = { onUiThread },
        wakeUiThread = { wakes++ },
        canRun = { idle },
        isClosed = { closed },
        beforeEach = { beforeEach() },
        onException = { errors.add(it) },
    )

    private fun submit(name: String) = queue.submit { log.add(name) }

    private fun offUiThread(block: () -> Unit) {
        onUiThread = false
        block()
        onUiThread = true
    }

    @Test
    fun `mutations requested during a dispatch run in order when it ends`() {
        idle = false
        submit("fullscreen")
        submit("title")
        assertEquals(emptyList(), log)

        idle = true
        queue.flush()
        assertEquals(listOf("fullscreen", "title"), log)
    }

    @Test
    fun `off-thread mutations wake the UI thread and stay ahead of later ones`() {
        offUiThread {
            submit("a")
            submit("b")
        }
        assertEquals(emptyList(), log)
        assertEquals(2, wakes)

        submit("c")
        assertEquals(listOf("a", "b", "c"), log)
    }

    @Test
    fun `a mutation requested by a running mutation runs after it`() {
        queue.submit {
            log.add("show begins")
            submit("hide")
            queue.flush()
            log.add("show ends")
        }
        assertTrue(queue.hasPending())
        queue.flush()
        assertEquals(listOf("show begins", "show ends", "hide"), log)
    }

    @Test
    fun `mutations that keep requesting the next one leave the event loop running`() {
        var steps = 0
        fun animate() {
            check(++steps < 100) { "One flush ran the whole animation" }
            queue.submit(::animate)
        }
        queue.submit(::animate)
        assertEquals(1, steps)
        queue.flush()
        assertEquals(2, steps)
        assertTrue(queue.hasPending())
    }

    @Test
    fun `a latched resize is applied before each mutation`() {
        var latched: String? = "resize 1"
        beforeEach = {
            latched?.let(log::add)
            latched = null
        }
        idle = false
        queue.submit {
            log.add("a")
            latched = "resize 2"
        }
        submit("b")
        idle = true
        queue.flush()
        assertEquals(listOf("resize 1", "a", "resize 2", "b"), log)
    }

    @Test
    fun `closing drops everything still queued`() {
        idle = false
        queue.submit {
            log.add("close")
            closed = true
        }
        submit("after close")
        idle = true
        queue.flush()
        submit("later")
        assertEquals(listOf("close"), log)
    }

    @Test
    fun `a failing mutation is reported and does not block the next`() {
        val failure = IllegalStateException("icon rejected")
        idle = false
        queue.submit { throw failure }
        submit("next")
        idle = true
        queue.flush()
        assertEquals(listOf<Throwable>(failure), errors)
        assertEquals(listOf("next"), log)
    }
}
