package dev.composedcomp.harness

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * A passive trace of the colour and theme messages one window receives, sent (`WH_CALLWNDPROC`) or posted
 * (`WH_GETMESSAGE`): hooks on the calling thread, which must be the window's, that record the message and pass it on
 * unchanged. [close] removes them, on the same thread.
 */
internal class Win32MessageTrace private constructor(private val hwnd: Long) : AutoCloseable {
    class Message(val name: String, val wParam: Long, val text: String?) {
        override fun toString(): String = if (text != null) "$name(\"$text\")" else "$name(wParam=$wParam)"
    }

    val messages = ConcurrentLinkedQueue<Message>()
    private val arena = Arena.ofShared()
    private var sentHook = MemorySegment.NULL
    private var postedHook = MemorySegment.NULL

    /** WH_CALLWNDPROC: lParam is a CWPSTRUCT { LPARAM lParam; WPARAM wParam; UINT message; HWND hwnd; }. */
    @Suppress("unused")
    private fun onSent(code: Int, wParam: Long, lParam: MemorySegment): Long {
        if (code >= 0) record(lParam.reinterpret(32L), hwndAt = 24L, messageAt = 16L, wParamAt = 8L, lParamAt = 0L)
        return callNext.invokeExact(sentHook, code, wParam, lParam) as Long
    }

    /** WH_GETMESSAGE: lParam is a MSG { HWND hwnd; UINT message; WPARAM wParam; LPARAM lParam; … }; wParam PM_REMOVE. */
    @Suppress("unused")
    private fun onPosted(code: Int, wParam: Long, lParam: MemorySegment): Long {
        if (code >= 0 && wParam == PM_REMOVE) record(lParam.reinterpret(32L), hwndAt = 0L, messageAt = 8L, wParamAt = 16L, lParamAt = 24L)
        return callNext.invokeExact(postedHook, code, wParam, lParam) as Long
    }

    private fun record(m: MemorySegment, hwndAt: Long, messageAt: Long, wParamAt: Long, lParamAt: Long) {
        try {
            if (m.get(ValueLayout.JAVA_LONG, hwndAt) != hwnd) return
            val message = m.get(ValueLayout.JAVA_INT, messageAt)
            val name = TRACED[message] ?: return
            val lParam = m.get(ValueLayout.JAVA_LONG, lParamAt)
            val text = if (message == WM_SETTINGCHANGE && lParam != 0L) readWide(lParam) else null
            messages.add(Message(name, m.get(ValueLayout.JAVA_LONG, wParamAt), text))
        } catch (_: Throwable) {
            // An upcall must not throw: a message the trace can't read goes unrecorded.
        }
    }

    override fun close() {
        if (sentHook != MemorySegment.NULL) unhook.invokeExact(sentHook) as Int
        if (postedHook != MemorySegment.NULL) unhook.invokeExact(postedHook) as Int
        sentHook = MemorySegment.NULL
        postedHook = MemorySegment.NULL
        arena.close()
    }

    companion object {
        private const val WH_GETMESSAGE = 3
        private const val WH_CALLWNDPROC = 4
        private const val PM_REMOVE = 1L
        private const val WM_SETTINGCHANGE = 0x001A
        private val TRACED = mapOf(
            WM_SETTINGCHANGE to "WM_SETTINGCHANGE",
            0x0015 to "WM_SYSCOLORCHANGE",
            0x031A to "WM_THEMECHANGED",
            0x0320 to "WM_DWMCOLORIZATIONCOLORCHANGED",
        )

        private val linker = Linker.nativeLinker()
        private val user32 = SymbolLookup.libraryLookup("user32.dll", Arena.global())
        private val kernel32 = SymbolLookup.libraryLookup("kernel32.dll", Arena.global())
        private val hookDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)
        private val setHook = linker.downcallHandle(
            user32.find("SetWindowsHookExW").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
        )
        private val callNext = linker.downcallHandle(
            user32.find("CallNextHookEx").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS),
        )
        private val unhook = linker.downcallHandle(
            user32.find("UnhookWindowsHookEx").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
        )
        private val currentThreadId = linker.downcallHandle(
            kernel32.find("GetCurrentThreadId").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT),
        )

        /** Starts tracing [hwnd]'s messages; call on the window's thread. */
        fun install(hwnd: Long): Win32MessageTrace {
            val trace = Win32MessageTrace(hwnd)
            val type = MethodType.methodType(Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, MemorySegment::class.java)
            val lookup = MethodHandles.privateLookupIn(Win32MessageTrace::class.java, MethodHandles.lookup())
            val thread = currentThreadId.invokeExact() as Int
            fun hook(kind: Int, method: String): MemorySegment {
                val target = lookup.findVirtual(Win32MessageTrace::class.java, method, type).bindTo(trace)
                val stub = linker.upcallStub(target, hookDescriptor, trace.arena)
                val handle = setHook.invokeExact(kind, stub, MemorySegment.NULL, thread) as MemorySegment
                check(handle != MemorySegment.NULL) { "SetWindowsHookExW($kind) failed" }
                return handle
            }
            try {
                trace.sentHook = hook(WH_CALLWNDPROC, "onSent")
                trace.postedHook = hook(WH_GETMESSAGE, "onPosted")
            } catch (t: Throwable) {
                trace.close()
                throw t
            }
            return trace
        }

        private fun readWide(address: Long): String {
            val s = MemorySegment.ofAddress(address).reinterpret(512L)
            val sb = StringBuilder()
            var i = 0L
            while (i < 510L) {
                val c = s.get(ValueLayout.JAVA_CHAR_UNALIGNED, i)
                if (c == '\u0000') break
                sb.append(c)
                i += 2
            }
            return sb.toString()
        }
    }
}
