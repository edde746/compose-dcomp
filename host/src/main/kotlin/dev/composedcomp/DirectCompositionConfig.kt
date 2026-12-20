package dev.composedcomp

import java.nio.file.Path

/**
 * Immutable configuration used when creating a DirectComposition-hosted Compose window.
 */
public data class DirectCompositionConfig(
    public val title: String = "Compose DirectComposition",
    public val widthDp: Int = 1024,
    public val heightDp: Int = 720,
    public val x: Int = Int.MIN_VALUE,
    public val y: Int = Int.MIN_VALUE,
    public val resizable: Boolean = true,
    public val decorated: Boolean = true,
    public val visibleOnStart: Boolean = true,
    public val darkTitleBar: Boolean = true,
    public val alwaysOnTop: Boolean = false,
    public val preferWarp: Boolean = false,
    public val enableDebugLayer: Boolean = false,
    public val vsync: Boolean = true,
    public val nativeLibraryPath: Path? = null,
    public val appId: String = "dev.composedcomp",
    /**
     * Optional placement snapshot restored before the window first becomes visible
     * (position, size, and placement mode — flash-free on Windows and Wayland).
     */
    public val initialPlacement: WindowPlacementSnapshot? = null,
    /**
     * When `true` and [decorated] is `true`, automatically draws a client-side window frame
     * (title bar, move/resize hit zones, and window menu) on compositors that do not provide
     * server-side decorations (such as GNOME/Mutter on Wayland). Set to `false` if your app
     * draws its own custom title bar using `startWindowMove`, `startWindowResize`, and `showWindowMenu`.
     */
    public val autoClientSideDecorations: Boolean = true,
) {
    init {
        require(widthDp > 0) { "widthDp must be > 0, got $widthDp" }
        require(heightDp > 0) { "heightDp must be > 0, got $heightDp" }
        initialPlacement?.let { p ->
            require(p.width > 0 && p.height > 0) {
                "initialPlacement dimensions must be > 0, got ${p.width}x${p.height}"
            }
        }
    }
}
