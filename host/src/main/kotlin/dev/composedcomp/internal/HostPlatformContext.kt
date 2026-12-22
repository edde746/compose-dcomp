package dev.composedcomp.internal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.DefaultArchitectureComponentsOwner
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformOutOfFrameExecutor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.TaskDispatchers
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.createPlatformClipboard
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.shims.Win32PointerIcon
import dev.composedcomp.shims.Win32RuntimeHooks
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

internal class HostWindowInfo : WindowInfo {
    override var isWindowFocused: Boolean by mutableStateOf(false)
    override var containerSize: IntSize by mutableStateOf(IntSize.Zero)
    override var containerDpSize: DpSize by mutableStateOf(DpSize.Zero)
    override var keyboardModifiers: PointerKeyboardModifiers by mutableStateOf(PointerKeyboardModifiers())
}

internal class HostPlatformContext(
    override val windowInfo: WindowInfo,
    override val uriHandler: UriHandler,
    override val outOfFrameExecutor: PlatformOutOfFrameExecutor,
    private val state: DirectCompositionWindowState,
    private val ime: NativeImeController,
    private val setCursor: (cursorId: Int) -> Unit,
) : PlatformContext {
    /** One owner per window, so back navigation, view models and saved state are not shared across windows. */
    val architectureComponents = WindowArchitectureComponents()

    override val architectureComponentsOwner: DefaultArchitectureComponentsOwner
        get() = architectureComponents.owner

    override val clipboard: Clipboard = createPlatformClipboard()

    override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing =
        ime.startInputMethod(request)

    override val taskDispatchers: TaskDispatchers = object : TaskDispatchers {
        override val Default: CoroutineDispatcher = Dispatchers.Default
        override val IO: CoroutineDispatcher = Dispatchers.IO
    }

    override val inputModeManager: InputModeManager = object : InputModeManager {
        override var inputMode: InputMode by mutableStateOf(InputMode.Keyboard)
        override fun requestInputMode(inputMode: InputMode): Boolean {
            this.inputMode = inputMode
            return true
        }
    }

    override val viewConfiguration: ViewConfiguration = object : ViewConfiguration {
        override val longPressTimeoutMillis: Long get() = 500L
        override val doubleTapTimeoutMillis: Long get() = state.doubleClickTimeoutMillis
        override val doubleTapMinTimeMillis: Long get() = 40L
        override val touchSlop: Float get() = 18f * state.dpiScale
    }

    override val fontFamilyResolver: FontFamily.Resolver = createFontFamilyResolver()

    override val isWindowTransparent: Boolean = true

    override fun setPointerIcon(pointerIcon: PointerIcon) {
        setCursor((pointerIcon as? Win32PointerIcon)?.cursorId ?: Win32RuntimeHooks.CURSOR_ARROW)
    }
}

internal fun validateAndNormalizeUri(raw: String): String {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "URI must not be blank" }
    val parsed = try {
        URI(trimmed)
    } catch (e: URISyntaxException) {
        throw IllegalArgumentException("Invalid URI syntax: $raw", e)
    }
    require(parsed.isAbsolute) { "URI must include an explicit scheme: $raw" }
    val scheme = parsed.scheme.lowercase(Locale.ROOT)
    require(scheme == "http" || scheme == "https" || scheme == "mailto") {
        "Unsupported URI scheme '$scheme'; only http, https, and mailto are allowed"
    }
    return parsed.toASCIIString()
}

/** Failures surface as [IllegalArgumentException], which is what [UriHandler.openUri] documents. */
internal class HostUriHandler(private val native: DcompNative, private val isWayland: Boolean) : UriHandler {
    override fun openUri(uri: String) {
        val validated = validateAndNormalizeUri(uri)
        if (!isWayland) {
            val result = native.openUri(validated)
            require(result == DcompAbi.OK) { "Windows could not open $validated: ${DcompAbi.resultName(result)}" }
            return
        }
        try {
            // ProcessBuilder spawns without fork() inside the JVM process and reaps the child.
            ProcessBuilder("xdg-open", validated)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (e: IOException) {
            throw IllegalArgumentException("Could not run xdg-open for $validated", e)
        }
    }
}

/**
 * Verifies that `:shims` precedes the upstream Compose and Skiko jars on the classpath. A shadowed shim would pull
 * in AWT much later, with an error that says nothing about the classpath.
 */
internal fun checkShimsActive() {
    val loader = Win32RuntimeHooks::class.java.classLoader
    fun origin(cls: Class<*>): String? = cls.protectionDomain.codeSource?.location?.toString()

    val expected = origin(Win32RuntimeHooks::class.java)
    val shadowed = SHIM_CLASSES
        .map { Class.forName(it, false, loader) }
        .filter { origin(it) != expected }
    check(shadowed.isEmpty()) {
        "The compose-dcomp shims must precede ui-desktop, foundation-desktop and skiko-awt on the classpath. " +
            "Shadowed: " + shadowed.joinToString { "${it.name} from ${origin(it)}" }
    }
    // In a merged jar every class has the same origin, so check which copy won the merge.
    check(PointerIcon.Default is Win32PointerIcon) {
        "The merged application jar contains upstream copies of the classes compose-dcomp shims replace. " +
            "Merge the shims jar before ui-desktop, foundation-desktop and skiko-awt."
    }
}

private val SHIM_CLASSES = listOf(
    "androidx.compose.ui.Actuals_desktopKt",
    "androidx.compose.ui.platform.PlatformClipboard_desktopKt",
    "androidx.compose.ui.input.pointer.PointerIcon_desktopKt",
    "androidx.compose.ui.text.intl.DesktopPlatformLocale_desktopKt",
    "androidx.compose.foundation.gestures.DesktopScrollable_desktopKt",
    "androidx.compose.foundation.text.TextFieldKeyInput_desktopKt",
    "androidx.compose.foundation.internal.ClipboardUtils_desktopKt",
    "androidx.compose.foundation.text.input.internal.selection.ClipboardPasteState",
    "org.jetbrains.skiko.MainUIDispatcher_awtKt",
)
