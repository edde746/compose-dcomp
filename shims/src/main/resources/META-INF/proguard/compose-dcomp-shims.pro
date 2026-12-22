# ProGuard rules for dev.edde746:compose-dcomp-shims

# Loaded by kotlinx.coroutines through META-INF/services
-keep class dev.composedcomp.shims.Win32MainDispatcherFactory { public <init>(); }

# DirectCompositionWindow looks these classes up by name to verify that this jar precedes the upstream ones
-keep class androidx.compose.ui.Actuals_desktopKt
-keep class androidx.compose.ui.platform.PlatformClipboard_desktopKt
-keep class androidx.compose.ui.input.pointer.PointerIcon_desktopKt
-keep class androidx.compose.ui.text.intl.DesktopPlatformLocale_desktopKt
-keep class androidx.compose.foundation.gestures.DesktopScrollable_desktopKt
-keep class androidx.compose.foundation.text.TextFieldKeyInput_desktopKt
-keep class androidx.compose.foundation.internal.ClipboardUtils_desktopKt
-keep class androidx.compose.foundation.text.input.internal.selection.ClipboardPasteState
-keep class org.jetbrains.skiko.MainUIDispatcher_awtKt
