# ProGuard / R8 consumer rules for dev.edde746:compose-dcomp-host

# Java 25 FFM upcall bridge methods bound reflectively via MethodHandles.lookup().bind(...)
-keep class dev.composedcomp.internal.DcompNative$EventUpcallBridge {
    public void invoke(java.lang.foreign.MemorySegment, java.lang.foreign.MemorySegment);
}
-keep class dev.composedcomp.internal.DcompNative$SyncResizeUpcallBridge {
    public void invoke(java.lang.foreign.MemorySegment, int, int, float);
}
-keep class dev.composedcomp.internal.DcompNative$ImeUpcallBridge {
    public void invoke(java.lang.foreign.MemorySegment, int, java.lang.foreign.MemorySegment, int, int, int);
}

# Runtime shim verification reflection target (DirectCompositionWindow.verifyZeroAwtShimsActive)
-keep class androidx.compose.ui.Actuals_desktopKt {
    public static kotlin.coroutines.CoroutineContext getPostDelayedDispatcher();
}

# Skiko C++ JNI looks up fields and callbacks across org.jetbrains.skia.** and org.jetbrains.skiko.Library
-keep class org.jetbrains.skia.** { *; }
-keep class org.jetbrains.skiko.Library {
    public static final org.jetbrains.skiko.Library INSTANCE;
    public void load();
}
