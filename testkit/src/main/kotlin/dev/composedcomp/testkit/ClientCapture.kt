package dev.composedcomp.testkit

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** Tightly packed, opaque BGRA8 pixels. */
public class CapturedImage(public val width: Int, public val height: Int, public val bgra: ByteArray)

/** Reads the DWM-composited client area of a window back from the screen. Windows only. */
public object ClientCapture {
    public fun capture(hwnd: Long): CapturedImage = Arena.ofConfined().use { arena ->
        check(TestkitNative.isWindows) { "ClientCapture is Windows only" }
        val outWidth = arena.allocate(ValueLayout.JAVA_INT)
        val outHeight = arena.allocate(ValueLayout.JAVA_INT)
        // The size probe reports "buffer too small"; only the filled-in size matters.
        TestkitNative.capture(hwnd, MemorySegment.NULL, 0, outWidth, outHeight)
        val width = outWidth.get(ValueLayout.JAVA_INT, 0L)
        val height = outHeight.get(ValueLayout.JAVA_INT, 0L)
        check(width > 0 && height > 0) { "Window has no client area to capture (${width}x$height)" }

        val bytes = width * height * 4
        val buffer = arena.allocate(bytes.toLong())
        val res = TestkitNative.capture(hwnd, buffer, bytes, outWidth, outHeight)
        check(res == TestkitNative.OK) { "dcomp_capture_client_bgra failed ($res)" }
        CapturedImage(width, height, buffer.toArray(ValueLayout.JAVA_BYTE))
    }
}
