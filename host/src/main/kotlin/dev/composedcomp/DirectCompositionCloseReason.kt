package dev.composedcomp

/**
 * Why `runDirectCompositionWindow`'s `onCloseRequest` is called. Every request leaves the window and the UI thread
 * running until the app calls [DirectCompositionWindowState.close], so an app can end its own work on its UI thread
 * (`Dispatchers.Main`) first, then close; only then is the window torn down and the call returns.
 */
public sealed interface DirectCompositionCloseReason {
    /** The user asked: the window's close button (native or client-side), Alt+F4, the compositor's or taskbar's close. */
    public data object User : DirectCompositionCloseReason

    /**
     * The window can no longer be shown: its display connection is gone (Wayland: the compositor quit, restarted or
     * ended the connection over an error). The UI thread keeps running for the app's shutdown, but nothing is drawn or
     * received any more and requests to the window (hide, placement, title, clipboard…) do nothing.
     */
    public data object WindowLost : DirectCompositionCloseReason

    /**
     * The host failed while running (for example an unrecoverable graphics device loss); [cause] also went to the
     * window's exception handler. As with [WindowLost], the UI thread keeps running for the app's shutdown, and the
     * window is no longer drawn or changed. Failures while the window opens are thrown from
     * `runDirectCompositionWindow` instead.
     */
    public data class Failure(public val cause: Throwable) : DirectCompositionCloseReason
}
