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
) {
    init {
        require(widthDp > 0) { "widthDp must be > 0, got $widthDp" }
        require(heightDp > 0) { "heightDp must be > 0, got $heightDp" }
    }
}
