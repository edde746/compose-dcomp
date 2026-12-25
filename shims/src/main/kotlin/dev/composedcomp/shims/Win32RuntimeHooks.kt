package dev.composedcomp.shims

import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.platform.ClipEntry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext

/**
 * Hook table connecting the zero-AWT Compose classpath shims to the active compose-dcomp window
 * (Win32 or Wayland).
 */
public object Win32RuntimeHooks {
    /** The live UI thread dispatcher, or `null` while no window exists. */
    @Volatile
    public var uiDispatcher: CoroutineDispatcher? = null
        internal set

    @Volatile
    public var isOnUiThread: (() -> Boolean)? = null

    /** Clipboard hooks are called on the UI thread only. */
    @Volatile
    public var clipboardGetText: (() -> String?)? = null

    @Volatile
    public var clipboardSetText: ((String) -> Unit)? = null

    /** Format query that never transfers clipboard data. */
    @Volatile
    public var clipboardHasText: (() -> Boolean)? = null

    /** Lines (vertical) or characters (horizontal) per wheel notch of the current scroll event; `-1` scrolls by page. */
    @Volatile
    public var lastWheelScrollLines: Int = 3

    /**
     * Whether the current scroll event comes from a touchpad. Its deltas are fractions of a notch, and each notch
     * scrolls by [lastWheelNotchPx] whatever the list's size.
     */
    @Volatile
    public var lastWheelIsPrecise: Boolean = false

    /** Physical pixels per notch of the current scroll event if it [comes from a touchpad][lastWheelIsPrecise]. */
    @Volatile
    public var lastWheelNotchPx: Float = 1f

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

    /** Publishes the live UI [dispatcher] after moving all queued `Dispatchers.Main` work onto it in FIFO order. */
    public fun attachUiDispatcher(dispatcher: CoroutineDispatcher) {
        PreWindowMainQueue.attach(dispatcher)
    }

    /** Withdraws the UI dispatcher; later `Dispatchers.Main` work waits for the next window. */
    public fun detachUiDispatcher() {
        PreWindowMainQueue.detach()
    }

    /**
     * Hands a task left in a closed window's dispatcher back to `Dispatchers.Main`, ahead of work queued since the
     * detach. Tasks must be offered in their original order.
     *
     * Returns `false`, without queueing it, when the task was not dispatched through `Dispatchers.Main`.
     */
    public fun requeueMain(context: CoroutineContext, block: Runnable): Boolean =
        PreWindowMainQueue.requeue(context, block)
}

/** Zero-AWT [PointerIcon] token naming a system cursor (`CURSOR_*`). */
public data class Win32PointerIcon(public val cursorId: Int) : PointerIcon

/** Zero-AWT plain-text payload stored inside [ClipEntry]. */
public data class Win32ClipText(public val text: String)

internal fun ClipEntry.plainTextOrNull(): String? = when (val native = nativeClipEntry) {
    is Win32ClipText -> native.text
    is CharSequence -> native.toString()
    else -> null
}
