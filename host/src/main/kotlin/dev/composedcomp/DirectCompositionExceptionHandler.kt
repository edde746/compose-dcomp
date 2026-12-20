package dev.composedcomp

/**
 * Handles uncaught exceptions thrown during Compose recomposition, layout, drawing,
 * input delivery, or UI coroutine execution so user code errors cannot wedge the Win32 loop.
 */
public fun interface DirectCompositionExceptionHandler {
    public fun onException(throwable: Throwable)

    public companion object {
        /**
         * Logs the stack trace to standard error and keeps the render loop alive when possible.
         */
        public val Default: DirectCompositionExceptionHandler = DirectCompositionExceptionHandler { throwable ->
            System.err.println("[compose-dcomp] Uncaught UI exception: ${throwable.stackTraceToString()}")
        }
    }
}
