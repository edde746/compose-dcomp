package dev.composedcomp

/**
 * Receives exceptions thrown by application code during composition, layout, drawing, input delivery and UI
 * coroutines. See [runDirectCompositionWindow] for which of them also end the window.
 */
public fun interface DirectCompositionExceptionHandler {
    public fun onException(throwable: Throwable)

    public companion object {
        /**
         * Logs the stack trace to standard error.
         */
        public val Default: DirectCompositionExceptionHandler = DirectCompositionExceptionHandler { throwable ->
            System.err.println("[compose-dcomp] Uncaught UI exception: ${throwable.stackTraceToString()}")
        }
    }
}
