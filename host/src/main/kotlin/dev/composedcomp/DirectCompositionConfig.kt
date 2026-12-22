package dev.composedcomp

import java.nio.file.Path

/**
 * Settings that are fixed when the window is created. Everything that can change later (title, visibility,
 * placement, dark title bar, ...) lives in [DirectCompositionWindowState].
 */
public data class DirectCompositionConfig(
    public val widthDp: Int = 1024,
    public val heightDp: Int = 720,
    /** Screen position in physical pixels, `Int.MIN_VALUE` for the system default. Ignored on Wayland. */
    public val x: Int = Int.MIN_VALUE,
    /** Screen position in physical pixels, `Int.MIN_VALUE` for the system default. Ignored on Wayland. */
    public val y: Int = Int.MIN_VALUE,
    public val resizable: Boolean = true,
    public val decorated: Boolean = true,
    /** Renders on the CPU (WARP on Windows, a software EGL driver on Linux). */
    public val preferWarp: Boolean = false,
    /** Enables graphics debug validation and fills [DirectCompositionRunResult.diagnostics]. */
    public val enableDebugLayer: Boolean = false,
    public val vsync: Boolean = true,
    public val nativeLibraryPath: Path? = null,
    /**
     * Wayland `app_id`, which must match the name of the application's `.desktop` file for the compositor to show
     * the right icon. Ignored on Windows.
     */
    public val appId: String = "dev.composedcomp",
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
    }
}
