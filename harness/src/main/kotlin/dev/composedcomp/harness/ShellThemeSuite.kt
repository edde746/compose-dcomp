package dev.composedcomp.harness

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowSystemTheme
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.delay
import java.lang.foreign.Arena
import java.util.concurrent.atomic.AtomicReference

private const val PERSONALIZE = """HKCU\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize"""
private const val SHELL_VALUE = "SystemUsesLightTheme"
private const val WM_SETTINGCHANGE = 0x001A

/**
 * `shelltheme` (Windows, opt-in: it changes the user's taskbar colour setting for a moment): `shellTheme` follows a live
 * `SystemUsesLightTheme` switch, apart from `systemTheme` (`AppsUseLightTheme`). The value is flipped in the registry
 * and the window is sent the `ImmersiveColorSet` setting change Windows sends with it, then the value is put back as it
 * was (deleted when it was unset) and the window told again; the value is put back however the suite ends.
 */
@OptIn(UnsafeNativeHandleApi::class)
internal fun runShellThemeSuite() {
    println("[shelltheme] Testing that shellTheme follows SystemUsesLightTheme live, apart from systemTheme...")
    val original = readShellValue()
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp shell theme")
    val failure = AtomicReference<String?>("the suite didn't run")
    try {
        runDirectCompositionWindow(
            state = state,
            config = DirectCompositionConfig(title = state.title, widthDp = 480, heightDp = 320),
            onCloseRequest = { state.close() },
        ) {
            Box(Modifier.fillMaxSize())
            LaunchedEffect(Unit) {
                try {
                    val expected = if (original == 0) WindowSystemTheme.Dark else WindowSystemTheme.Light
                    // Unset reads as Unknown at start, as compose-dcomp has no value to read.
                    val initial = state.shellTheme
                    check(initial == expected || original == null && initial == WindowSystemTheme.Unknown) {
                        "shellTheme $initial at start, SystemUsesLightTheme=$original"
                    }
                    val apps = state.systemTheme
                    val flipped = if (original == 0) 1 else 0
                    writeShellValue(flipped)
                    notifyImmersiveColorSet(hwnd)
                    val want = if (flipped == 0) WindowSystemTheme.Dark else WindowSystemTheme.Light
                    check(awaitTheme(state, want)) { "shellTheme ${state.shellTheme} after SystemUsesLightTheme=$flipped, want $want" }
                    check(state.systemTheme == apps) { "systemTheme moved to ${state.systemTheme} with the shell's value alone" }
                    println("[shelltheme] SystemUsesLightTheme=$flipped -> shellTheme=${state.shellTheme}, systemTheme=${state.systemTheme}")
                    writeShellValue(original)
                    notifyImmersiveColorSet(hwnd)
                    val back = if (original == null) WindowSystemTheme.Unknown else expected
                    check(awaitTheme(state, back)) { "shellTheme ${state.shellTheme} after restoring, want $back" }
                    println("[shelltheme] restored SystemUsesLightTheme=$original -> shellTheme=${state.shellTheme}")
                    failure.set(null)
                } catch (e: Throwable) {
                    failure.set(e.message ?: e.toString())
                } finally {
                    state.close()
                }
            }
        }
    } finally {
        if (readShellValue() != original) writeShellValue(original)
    }
    failure.get()?.let { error("[shelltheme] failed: $it") }
    println("[shelltheme] PASSED")
}

private suspend fun awaitTheme(state: DirectCompositionWindowState, want: WindowSystemTheme): Boolean {
    repeat(40) {
        if (state.shellTheme == want) return true
        delay(50L)
    }
    return state.shellTheme == want
}

/** What Windows sends every top-level window as the colour settings change. */
private fun notifyImmersiveColorSet(hwnd: Long) = Arena.ofConfined().use { a ->
    val area = a.allocateFrom("ImmersiveColorSet", Charsets.UTF_16LE)
    Win32TestBridge.sendMessage(hwnd, WM_SETTINGCHANGE, 0L, area.address())
}

private fun readShellValue(): Int? {
    val process = ProcessBuilder("reg", "query", PERSONALIZE, "/v", SHELL_VALUE).redirectErrorStream(true).start()
    val out = process.inputStream.bufferedReader().readText()
    if (process.waitFor() != 0) return null
    return Regex("""$SHELL_VALUE\s+REG_DWORD\s+0x([0-9a-fA-F]+)""").find(out)?.groupValues?.get(1)?.toInt(16)
}

/** Sets the shell's value, or deletes it for null. */
private fun writeShellValue(value: Int?) {
    val command = if (value == null) {
        listOf("reg", "delete", PERSONALIZE, "/v", SHELL_VALUE, "/f")
    } else {
        listOf("reg", "add", PERSONALIZE, "/v", SHELL_VALUE, "/t", "REG_DWORD", "/d", value.toString(), "/f")
    }
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    process.inputStream.readAllBytes()
    check(process.waitFor() == 0) { "${command.joinToString(" ")} failed" }
}
