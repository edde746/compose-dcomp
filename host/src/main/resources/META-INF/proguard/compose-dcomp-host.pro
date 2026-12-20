# ProGuard / R8 rules for dev.edde746:compose-dcomp-host

# Keep public compose-dcomp API surface
-keep public class dev.composedcomp.** {
    public protected *;
}

# Java 25 FFM upcall bridge methods bound reflectively via MethodHandles.lookup().bind(...)
-keep class dev.composedcomp.internal.DcompNative$EventUpcallBridge {
    public void invoke(java.lang.foreign.MemorySegment, java.lang.foreign.MemorySegment);
}
-keep class dev.composedcomp.internal.DcompNative$SyncResizeUpcallBridge {
    public void invoke(java.lang.foreign.MemorySegment, int, int, float);
}

# ComposeStartupPreloader / runtime shim verification reflection targets
-keep class androidx.compose.ui.Actuals_desktopKt {
    public static kotlinx.coroutines.CoroutineDispatcher getPostDelayedDispatcher();
}

# Keep Skiko native JNI bridge classes used by SkikoD3D12SurfaceHost
-keep class org.jetbrains.skia.** { *; }
-keep class org.jetbrains.skiko.Library { *; }
-keep class org.jetbrains.skiko.MainUIDispatcher_awtKt { *; }
