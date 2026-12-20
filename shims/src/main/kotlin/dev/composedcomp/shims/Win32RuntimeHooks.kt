package dev.composedcomp.shims

import androidx.compose.ui.input.pointer.PointerIcon
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Runtime hook table bridging zero-AWT Compose Desktop classpath shims to the active
 * DirectComposition Win32 host without introducing any AWT/Swing dependencies.
 */
public object Win32RuntimeHooks {
    @Volatile
    public var uiDispatcher: CoroutineDispatcher? = null

    @Volatile
    public var isOnUiThread: (() -> Boolean)? = null

    @Volatile
    public var clipboardGetText: (() -> String?)? = null

    @Volatile
    public var clipboardSetText: ((String) -> Unit)? = null

    @Volatile
    public var wheelScrollLinesProvider: (() -> Int)? = null

    /**
     * Most recent `SPI_GETWHEELSCROLLLINES` value delivered on `DCOMP_EVENT_MOUSE_WHEEL`
     * (`-1` represents Windows `WHEEL_PAGESCROLL`). Avoids a redundant Win32 SPI syscall per event.
     */
    @Volatile
    public var lastWheelScrollLines: Int = 3

    public const val CURSOR_ARROW: Int = 0
    public const val CURSOR_IBEAM: Int = 1
    public const val CURSOR_HAND: Int = 2
    public const val CURSOR_CROSS: Int = 3
    public const val CURSOR_WAIT: Int = 4
    public const val CURSOR_SIZE_NS: Int = 5
    public const val CURSOR_SIZE_WE: Int = 6
    public const val CURSOR_SIZE_NWSE: Int = 7
    public const val CURSOR_SIZE_NESW: Int = 8
    public const val CURSOR_SIZE_ALL: Int = 9
    public const val CURSOR_NO: Int = 10
    public const val CURSOR_NONE: Int = 11

    /**
     * Attaches the live UI thread [CoroutineDispatcher] and flushes any work dispatched onto
     * `Dispatchers.Main` before the window was created onto it in FIFO order.
     */
    public fun attachUiDispatcher(dispatcher: CoroutineDispatcher) {
        PreWindowMainQueue.attach(dispatcher)
    }

    /**
     * Detaches the active UI thread dispatcher (restoring [previous], or `null` so any subsequent
     * pre-window work queues cleanly for a future window).
     */
    public fun detachUiDispatcher(previous: CoroutineDispatcher? = null) {
        PreWindowMainQueue.detach(previous)
    }
}

/**
 * Zero-AWT [PointerIcon] token mapped directly to Win32 IDC_* system cursors.
 */
public data class Win32PointerIcon(public val cursorId: Int) : PointerIcon

/**
 * Zero-AWT plain-text payload stored inside [androidx.compose.ui.platform.ClipEntry].
 */
public data class Win32ClipText(public val text: String)
