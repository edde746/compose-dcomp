# ProGuard rules for dev.edde746:compose-dcomp-host

# FFM upcall targets bound by name through MethodHandles.lookup().bind(...)
-keep class dev.composedcomp.internal.DcompNative$EventUpcallBridge {
    public int invoke(java.lang.foreign.MemorySegment, java.lang.foreign.MemorySegment);
}
-keep class dev.composedcomp.internal.DcompNative$ImeUpcallBridge {
    public void invoke(java.lang.foreign.MemorySegment, java.lang.foreign.MemorySegment);
}

# Skiko native code resolves JNI methods, fields and callbacks by name
-keep class org.jetbrains.skia.** { *; }
-keep class org.jetbrains.skiko.** { *; }
