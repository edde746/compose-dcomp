package dev.composedcomp.harness

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowSystemTheme
import dev.composedcomp.runDirectCompositionWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.lang.foreign.Arena
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val PERSONALIZE = """Software\Microsoft\Windows\CurrentVersion\Themes\Personalize"""
private const val SHELL_VALUE = "SystemUsesLightTheme"
private const val UNSET = "unset"
private const val WM_SETTINGCHANGE = 0x001A
private const val LIGHT_SCHEME = "BreezeLight"
private const val DARK_SCHEME = "BreezeDark"

private val isWindows = System.getProperty("os.name", "").lowercase(Locale.ROOT).contains("win")

/**
 * `shelltheme` (opt-in, not in `all`): `shellTheme` and `systemTheme` follow a live change of the desktop's colour
 * preference. It changes a setting of the account it runs in for a moment, so run it on a test machine or account.
 *
 * - Windows: `SystemUsesLightTheme` (the taskbar's and Start's scheme) is flipped in the registry and the window is
 *   sent the `ImmersiveColorSet` setting change that Windows' Settings sends with it: `shellTheme` follows, while
 *   `systemTheme` (`AppsUseLightTheme`) stays. The suite runs only while the value is a `REG_DWORD` or unset; any other
 *   value, or one it can't read, fails the suite before anything is changed.
 * - Linux (KDE Plasma): the colour scheme is switched between Breeze Light and Breeze Dark with
 *   `plasma-apply-colorscheme`; the XDG Desktop Portal's `color-scheme` change reaches `systemTheme`, `shellTheme` and
 *   `isSystemInDarkTheme()`, and the switch back returns them.
 *
 * Before changing anything the suite saves the original in a journal ([ShellThemeJournal]: the registry value's type
 * and data; the scheme's name and the `kdeglobals` file), puts it back exactly at its end, however the suite ends, and
 * deletes the journal. A run that is killed before that leaves the journal behind: `shelltheme-restore`, which
 * `scripts/run_harness_suite.ps1` and `scripts/run_harness_linux.sh` run after every `shelltheme` run, and the next
 * `shelltheme` run put the original back from it.
 */
internal fun runShellThemeSuite() {
    restoreShellThemeLeftover()
    if (isWindows) runWindowsShellTheme() else runLinuxShellTheme()
}

/** `shelltheme-restore`: puts back the setting a killed `shelltheme` run left changed, from its journal. */
internal fun runShellThemeRestore() {
    if (!restoreShellThemeLeftover()) println("[shelltheme-restore] no journal at ${ShellThemeJournal.dir}: nothing to restore")
}

/** Puts back what the journal of a `shelltheme` run that didn't finish holds; false when there is none. */
private fun restoreShellThemeLeftover(): Boolean {
    if (!ShellThemeJournal.exists()) return false
    println("[shelltheme] a journal from a run that didn't finish is at ${ShellThemeJournal.dir}: putting its setting back")
    if (isWindows) {
        val saved = checkNotNull(ShellThemeJournal.read(SHELL_VALUE)) { "the journal at ${ShellThemeJournal.dir} has no $SHELL_VALUE" }
        putBackShellValue(parseShellValue(saved.decodeToString()))
    } else {
        val scheme = checkNotNull(ShellThemeJournal.read("scheme")) { "the journal at ${ShellThemeJournal.dir} has no scheme" }.decodeToString()
        val file = ShellThemeJournal.read("kdeglobals")?.let { bytes ->
            val attributes = checkNotNull(ShellThemeJournal.read("kdeglobals.attributes")) { "the journal at ${ShellThemeJournal.dir} has no kdeglobals.attributes" }
            SavedFile.parse(bytes, attributes.decodeToString())
        }
        putBackColorScheme(scheme, file)
    }
    return true
}

// Windows

@OptIn(UnsafeNativeHandleApi::class)
private fun runWindowsShellTheme() {
    println("[shelltheme] Testing that shellTheme follows SystemUsesLightTheme live, apart from systemTheme...")
    val original = Win32Registry.read(PERSONALIZE, SHELL_VALUE)
    check(original == null || original.isDword) {
        "[shelltheme] refusing to run: $SHELL_VALUE is $original, not a REG_DWORD or unset; nothing was changed"
    }
    println("[shelltheme] $SHELL_VALUE is ${original ?: UNSET}")
    ShellThemeJournal.save(mapOf(SHELL_VALUE to (original?.serialize() ?: UNSET).encodeToByteArray()))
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
                    // Unset reads as Unknown, as compose-dcomp has no value to read.
                    val expected = shellThemeOf(original)
                    check(state.shellTheme == expected) { "shellTheme ${state.shellTheme} at start, $SHELL_VALUE ${original ?: UNSET}" }
                    val apps = state.systemTheme
                    val flipped = RegistryValue.dword(if (original?.dword == 0) 1 else 0)
                    Win32Registry.set(PERSONALIZE, SHELL_VALUE, flipped)
                    notifyImmersiveColorSet(hwnd)
                    val want = shellThemeOf(flipped)
                    check(awaitThemes(state, shell = want)) { "shellTheme ${state.shellTheme} after $SHELL_VALUE $flipped, want $want" }
                    // Held a moment: systemTheme stays the apps' through it.
                    delay(300L)
                    check(state.systemTheme == apps) { "systemTheme moved to ${state.systemTheme} with the shell's value alone" }
                    println("[shelltheme] $SHELL_VALUE $flipped -> shellTheme=${state.shellTheme}, systemTheme=${state.systemTheme}")
                    Win32Registry.set(PERSONALIZE, SHELL_VALUE, original)
                    notifyImmersiveColorSet(hwnd)
                    check(awaitThemes(state, shell = expected)) { "shellTheme ${state.shellTheme} after restoring, want $expected" }
                    println("[shelltheme] $SHELL_VALUE ${original ?: UNSET} again -> shellTheme=${state.shellTheme}")
                    failure.set(null)
                } catch (e: Throwable) {
                    failure.set(e.message ?: e.toString())
                } finally {
                    state.close()
                }
            }
        }
    } finally {
        putBackShellValue(original)
    }
    failure.get()?.let { error("[shelltheme] failed: $it") }
    println("[shelltheme] PASSED")
}

private fun shellThemeOf(value: RegistryValue?): WindowSystemTheme = when {
    value == null -> WindowSystemTheme.Unknown
    value.dword == 0 -> WindowSystemTheme.Dark
    else -> WindowSystemTheme.Light
}

private fun parseShellValue(saved: String): RegistryValue? = if (saved == UNSET) null else RegistryValue.parse(saved)

/** Sets [SHELL_VALUE] to [original] (its type and data, or unset) unless it already is, then deletes the journal. */
private fun putBackShellValue(original: RegistryValue?) {
    if (Win32Registry.read(PERSONALIZE, SHELL_VALUE) != original) Win32Registry.set(PERSONALIZE, SHELL_VALUE, original)
    ShellThemeJournal.delete()
    println("[shelltheme] $SHELL_VALUE is ${original ?: UNSET}, as it was")
}

/** What Windows sends every top-level window as the colour settings change. */
private fun notifyImmersiveColorSet(hwnd: Long) = Arena.ofConfined().use { a ->
    val area = a.allocateFrom("ImmersiveColorSet", Charsets.UTF_16LE)
    Win32TestBridge.sendMessage(hwnd, WM_SETTINGCHANGE, 0L, area.address())
}

// Linux (KDE Plasma)

private fun runLinuxShellTheme() {
    println("[shelltheme] Testing that systemTheme, shellTheme and isSystemInDarkTheme() follow a real portal colour-scheme change...")
    val schemes = colorSchemes()
    val original = checkNotNull(schemes.current) {
        "[shelltheme] refusing to run: plasma-apply-colorscheme names no current colour scheme; nothing was changed"
    }
    check(LIGHT_SCHEME in schemes.all && DARK_SCHEME in schemes.all) {
        "[shelltheme] refusing to run: $LIGHT_SCHEME or $DARK_SCHEME isn't installed (${schemes.all}); nothing was changed"
    }
    val kdeglobals = kdeglobalsPath()
    val originalFile = SavedFile.of(kdeglobals)
    println("[shelltheme] colour scheme $original, $kdeglobals ${originalFile ?: "absent"}")
    ShellThemeJournal.save(buildMap {
        put("scheme", original.encodeToByteArray())
        originalFile?.let {
            put("kdeglobals", it.bytes)
            put("kdeglobals.attributes", it.attributes().encodeToByteArray())
        }
    })
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp shell theme")
    val composedDark = AtomicReference<Boolean?>(null)
    val failure = AtomicReference<String?>("the suite didn't run")
    try {
        runDirectCompositionWindow(
            state = state,
            config = DirectCompositionConfig(title = state.title, widthDp = 480, heightDp = 320),
            onCloseRequest = { state.close() },
        ) {
            val dark = isSystemInDarkTheme()
            SideEffect { composedDark.set(dark) }
            Box(Modifier.fillMaxSize())
            LaunchedEffect(Unit) {
                try {
                    // The portal's first read is asynchronous.
                    repeat(100) { if (state.systemTheme == WindowSystemTheme.Unknown) delay(50L) }
                    val start = state.systemTheme
                    check(start != WindowSystemTheme.Unknown) { "the portal reports no colour-scheme preference (systemTheme Unknown)" }
                    check(state.shellTheme == start) { "shellTheme ${state.shellTheme} at start, systemTheme $start" }
                    val (target, want) = if (start == WindowSystemTheme.Dark) {
                        LIGHT_SCHEME to WindowSystemTheme.Light
                    } else {
                        DARK_SCHEME to WindowSystemTheme.Dark
                    }
                    withContext(Dispatchers.IO) { plasmaApplyColorScheme(target) }
                    check(awaitThemes(state, shell = want, system = want, composedDark = composedDark, tries = 200)) {
                        "after $target: systemTheme ${state.systemTheme}, shellTheme ${state.shellTheme}, isSystemInDarkTheme() ${composedDark.get()}; want $want"
                    }
                    println("[shelltheme] $target -> systemTheme=${state.systemTheme}, shellTheme=${state.shellTheme}, isSystemInDarkTheme()=${composedDark.get()}")
                    withContext(Dispatchers.IO) { plasmaApplyColorScheme(original) }
                    check(awaitThemes(state, shell = start, system = start, composedDark = composedDark, tries = 200)) {
                        "after $original again: systemTheme ${state.systemTheme}, shellTheme ${state.shellTheme}, isSystemInDarkTheme() ${composedDark.get()}; want $start"
                    }
                    println("[shelltheme] $original again -> systemTheme=${state.systemTheme}, shellTheme=${state.shellTheme}, isSystemInDarkTheme()=${composedDark.get()}")
                    failure.set(null)
                } catch (e: Throwable) {
                    failure.set(e.message ?: e.toString())
                } finally {
                    state.close()
                }
            }
        }
    } finally {
        putBackColorScheme(original, originalFile)
    }
    failure.get()?.let { error("[shelltheme] failed: $it") }
    println("[shelltheme] PASSED")
}

private class ColorSchemes(val all: List<String>, val current: String?)

/** `plasma-apply-colorscheme --list-schemes`: ` * <name>` lines, the current one marked `(current color scheme)`. */
private fun colorSchemes(): ColorSchemes {
    val out = plasmaApplyColorScheme("--list-schemes")
    val names = out.lineSequence().mapNotNull { Regex("""^\s*\*\s+(\S+)(\s+\(current color scheme\))?""").find(it) }.toList()
    return ColorSchemes(names.map { it.groupValues[1] }, names.firstOrNull { it.groupValues[2].isNotEmpty() }?.groupValues?.get(1))
}

/** Runs plasma-apply-colorscheme with [arg] (no display connection: it writes kdeglobals and notifies over D-Bus). */
private fun plasmaApplyColorScheme(arg: String): String {
    val pb = ProcessBuilder("plasma-apply-colorscheme", arg).redirectErrorStream(true)
    pb.environment()["QT_QPA_PLATFORM"] = "offscreen"
    val process = pb.start()
    val out = process.inputStream.bufferedReader().readText()
    check(process.waitFor(30L, TimeUnit.SECONDS) && process.exitValue() == 0) { "plasma-apply-colorscheme $arg failed: $out" }
    return out
}

private fun kdeglobalsPath(): Path =
    Path.of(System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() } ?: "${System.getProperty("user.home")}/.config", "kdeglobals")

/** A file's content, permissions and modification time. */
private class SavedFile(val bytes: ByteArray, val mode: String, val modifiedNanos: Long) {
    fun attributes(): String = "$mode $modifiedNanos"

    fun matches(path: Path): Boolean = of(path)?.let { it.bytes contentEquals bytes && it.attributes() == attributes() } == true

    /** Writes the file whole (a new file moved into place), then its permissions and modification time. */
    fun writeTo(path: Path) {
        if (!(of(path)?.bytes contentEquals bytes)) {
            val tmp = path.resolveSibling("${path.fileName}.compose-dcomp-restore")
            Files.write(tmp, bytes)
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode))
        Files.setLastModifiedTime(path, FileTime.from(modifiedNanos, TimeUnit.NANOSECONDS))
    }

    override fun toString(): String = "${bytes.size} bytes, $mode, modified ${FileTime.from(modifiedNanos, TimeUnit.NANOSECONDS)}"

    companion object {
        fun of(path: Path): SavedFile? = if (!Files.exists(path)) null else SavedFile(
            Files.readAllBytes(path),
            PosixFilePermissions.toString(Files.getPosixFilePermissions(path)),
            Files.getLastModifiedTime(path).to(TimeUnit.NANOSECONDS),
        )

        fun parse(bytes: ByteArray, attributes: String): SavedFile {
            val (mode, modified) = attributes.trim().split(' ')
            return SavedFile(bytes, mode, modified.toLong())
        }
    }
}

/**
 * Applies [scheme] unless it is current, puts kdeglobals back as [file] (content, permissions and modification time;
 * removed for null), then deletes the journal.
 */
private fun putBackColorScheme(scheme: String, file: SavedFile?) {
    if (colorSchemes().current != scheme) plasmaApplyColorScheme(scheme)
    val kdeglobals = kdeglobalsPath()
    if (file == null) Files.deleteIfExists(kdeglobals) else if (!file.matches(kdeglobals)) file.writeTo(kdeglobals)
    check(file?.matches(kdeglobals) ?: !Files.exists(kdeglobals)) { "$kdeglobals isn't as it was after putting it back" }
    ShellThemeJournal.delete()
    println("[shelltheme] colour scheme $scheme and $kdeglobals (${file ?: "absent"}) are as they were")
}

// Both

/** Waits up to [tries] × 50 ms for the window's themes (and Compose's dark flag) to read as wanted. */
private suspend fun awaitThemes(
    state: DirectCompositionWindowState,
    shell: WindowSystemTheme,
    system: WindowSystemTheme? = null,
    composedDark: AtomicReference<Boolean?>? = null,
    tries: Int = 40,
): Boolean {
    fun reached() = state.shellTheme == shell && (system == null || state.systemTheme == system) &&
        (composedDark == null || composedDark.get() == (system == WindowSystemTheme.Dark))
    repeat(tries) {
        if (reached()) return true
        delay(50L)
    }
    return reached()
}

/**
 * The original setting a `shelltheme` run changes, saved before it changes it: a directory of one file per item,
 * written whole and moved into place, under `%LOCALAPPDATA%\compose-dcomp` (Windows) or
 * `$XDG_STATE_HOME/compose-dcomp` (Linux), outside any checkout, so whichever run comes next finds it.
 */
private object ShellThemeJournal {
    val dir: Path = if (isWindows) {
        Path.of(checkNotNull(System.getenv("LOCALAPPDATA")) { "LOCALAPPDATA is unset" }, "compose-dcomp", "shelltheme-journal")
    } else {
        Path.of(
            System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() } ?: "${System.getProperty("user.home")}/.local/state",
            "compose-dcomp",
            "shelltheme-journal",
        )
    }

    fun exists(): Boolean = Files.isDirectory(dir)

    fun save(items: Map<String, ByteArray>) {
        check(!exists()) { "a journal is already at $dir" }
        val tmp = dir.resolveSibling("shelltheme-journal.tmp")
        deleteTree(tmp)
        Files.createDirectories(tmp)
        for ((name, bytes) in items) Files.write(tmp.resolve(name), bytes)
        Files.move(tmp, dir, StandardCopyOption.ATOMIC_MOVE)
        println("[shelltheme] saved the original to $dir")
    }

    fun read(name: String): ByteArray? = dir.resolve(name).takeIf { Files.isRegularFile(it) }?.let(Files::readAllBytes)

    fun delete() = deleteTree(dir)

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}
