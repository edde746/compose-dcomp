package consumer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerIcon
import dev.composedcomp.ClientSideWindowFrame
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.NativeUnderlayPlane
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.Win32PointerIcons
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.WindowPlacementSnapshot
import dev.composedcomp.WindowResizeEdge
import dev.composedcomp.runDirectCompositionWindow

@Suppress("unused")
@OptIn(UnsafeNativeHandleApi::class)
@Composable
private fun CompileCheckComposable(scope: DirectCompositionWindowScope, plane: CompositionPlane) {
    ClientSideWindowFrame(scope = scope, resizable = true, onCloseRequest = {}) {
        Box(Modifier.fillMaxSize()) {
            NativeUnderlayPlane(plane = plane, modifier = Modifier.fillMaxSize())
        }
    }
}

@Suppress("unused")
private fun compileCheckReference() {
    val state = DirectCompositionWindowState(
        initialTitle = "Consumer Check",
        initialPlacementMode = WindowPlacementMode.Normal,
    )
    val initialPlacement = WindowPlacementSnapshot(100, 100, 1280, 720, WindowPlacementMode.Normal)
    val cfg = DirectCompositionConfig(
        widthDp = 800,
        heightDp = 600,
        initialPlacement = initialPlacement,
        autoClientSideDecorations = true,
    )
    val handler = DirectCompositionExceptionHandler.Default
    val ref: (
        DirectCompositionWindowState,
        DirectCompositionConfig,
        DirectCompositionExceptionHandler,
        @Composable DirectCompositionWindowScope.() -> Unit,
    ) -> Unit = { s, c, h, content ->
        runDirectCompositionWindow(state = s, config = c, exceptionHandler = h, content = content)
    }
    check(state.title == "Consumer Check" && cfg.widthDp == 800 && handler == DirectCompositionExceptionHandler.Default)
    check(state.isVisible && state.isCursorVisible && state.doubleClickTimeoutMillis >= 100L)
    check(!state.usesClientSideDecorations && !state.isSystemDarkTheme || true)
    check(CompositionPlaneLayer.Underlay != CompositionPlaneLayer.Overlay)
    check(Win32PointerIcons.Hand != Win32PointerIcons.None)
    check(WindowResizeEdge.TopLeft != WindowResizeEdge.BottomRight)
    val scopeRef: (DirectCompositionWindowScope) -> Unit = { scope ->
        scope.startWindowMove()
        scope.startWindowResize(WindowResizeEdge.BottomRight)
        scope.showWindowMenu(10, 10)
        scope.injectKeyEvent(Key.Back, KeyEventType.KeyDown)
        scope.requestCommit()
        scope.addOnFramePresentedListener {}.close()
    }
    @Suppress("UNUSED_EXPRESSION")
    ref
    @Suppress("UNUSED_EXPRESSION")
    scopeRef
}

fun main(args: Array<String>) {
    // 1. Runs under --limit-modules java.base,java.logging,jdk.unsupported (zero java.desktop!).
    //    Confirm zero-AWT shims are active and not shadowed.
    val defaultIcon = PointerIcon.Default
    check(defaultIcon::class.java.name == "dev.composedcomp.shims.Win32PointerIcon") {
        "Expected zero-AWT Win32PointerIcon shim, got ${defaultIcon::class.java.name}"
    }
    val state = DirectCompositionWindowState(initialTitle = "Consumer Check")
    val config = DirectCompositionConfig(widthDp = 800, heightDp = 600)
    check(state.title == "Consumer Check" && config.widthDp == 800)

    val cl = DirectCompositionConfig::class.java.classLoader

    // 2. Verify bundled native host libraries inside the published compose-dcomp-host JAR.
    val expectAllNatives = args.contains("--expect-all-natives")
    val requiredResources = if (expectAllNatives) {
        listOf(
            "/natives/windows-x64/dcomp_host.dll",
            "/natives/windows-arm64/dcomp_host.dll",
            "/natives/linux-x64/libdcomp_host.so",
            "/natives/linux-arm64/libdcomp_host.so",
        )
    } else {
        val os = System.getProperty("os.name", "").lowercase()
        val arch = System.getProperty("os.arch", "amd64").lowercase()
        val cpu = if (arch.contains("aarch64") || arch.contains("arm64")) "arm64" else "x64"
        if (os.contains("win")) listOf("/natives/windows-$cpu/dcomp_host.dll")
        else listOf("/natives/linux-$cpu/libdcomp_host.so")
    }
    for (res in requiredResources) {
        val size = cl.getResourceAsStream(res.removePrefix("/"))?.use { it.readAllBytes().size } ?: 0
        check(size > 1024) {
            "Expected bundled native library resource '$res' in published compose-dcomp-host JAR (got $size bytes)"
        }
        println("consumer-check: verified bundled native '$res' ($size bytes)")
    }

    // 3. Verify consumer ProGuard rules are packaged in both shims and host JARs.
    for (pro in listOf(
        "META-INF/proguard/compose-dcomp-shims.pro",
        "META-INF/proguard/compose-dcomp-host.pro",
    )) {
        val text = cl.getResourceAsStream(pro)?.bufferedReader()?.use { it.readText() }
        check(!text.isNullOrBlank() && text.contains("-keep")) {
            "Expected non-empty ProGuard rules at '$pro'"
        }
        println("consumer-check: verified ProGuard rules '$pro' (${text.length} chars)")
    }

    println("consumer-check: OK (zero-AWT shims active under --limit-modules without java.desktop)")
}
