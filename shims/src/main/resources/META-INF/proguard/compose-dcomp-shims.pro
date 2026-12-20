# ProGuard / R8 rules for dev.edde746:compose-dcomp-shims

# Loaded by kotlinx.coroutines via META-INF/services/kotlinx.coroutines.internal.MainDispatcherFactory
-keep class dev.composedcomp.shims.Win32MainDispatcherFactory {
    public <init>();
}
-keep class dev.composedcomp.shims.** { *; }

# Zero-AWT Compose Multiplatform & Skiko classpath shims (checked via reflection / binary-compatible entrypoints)
-keep class androidx.compose.ui.Actuals_desktopKt {
    public static kotlinx.coroutines.CoroutineDispatcher getPostDelayedDispatcher();
    *;
}
-keep class androidx.compose.ui.input.pointer.PointerIcon_desktopKt { *; }
-keep class androidx.compose.ui.platform.PlatformClipboard_desktopKt { *; }
-keep class androidx.compose.ui.platform.Win32ShimClipboard* { *; }
-keep class androidx.compose.ui.text.intl.DesktopPlatformLocale_desktopKt { *; }
-keep class androidx.compose.ui.text.intl.DesktopPlatformLocale* { *; }
-keep class androidx.compose.foundation.gestures.DesktopScrollable_desktopKt { *; }
-keep class androidx.compose.foundation.internal.ClipboardUtils_desktopKt { *; }
-keep class androidx.compose.foundation.text.TextFieldKeyInput_desktopKt { *; }
-keep class androidx.compose.foundation.text.input.internal.selection.ClipboardPasteState {
    public static final int $stable;
    *;
}
-keep class org.jetbrains.skiko.MainUIDispatcher_awtKt { *; }
