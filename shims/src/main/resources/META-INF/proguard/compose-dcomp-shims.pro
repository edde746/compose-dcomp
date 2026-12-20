# ProGuard / R8 consumer rules for dev.edde746:compose-dcomp-shims

# Loaded by kotlinx.coroutines via META-INF/services/kotlinx.coroutines.internal.MainDispatcherFactory
-keep class dev.composedcomp.shims.Win32MainDispatcherFactory {
    public <init>();
    public int getLoadPriority();
    public kotlinx.coroutines.MainCoroutineDispatcher createDispatcher(java.util.List);
    public java.lang.String hintOnError();
}

# Runtime shim verification reflection target (DirectCompositionWindow.verifyZeroAwtShimsActive)
-keep class androidx.compose.ui.Actuals_desktopKt {
    public static kotlin.coroutines.CoroutineContext getPostDelayedDispatcher();
}

# Compose stability metadata field inspected on ClipboardPasteState
-keep class androidx.compose.foundation.text.input.internal.selection.ClipboardPasteState {
    public static final int $stable;
}
