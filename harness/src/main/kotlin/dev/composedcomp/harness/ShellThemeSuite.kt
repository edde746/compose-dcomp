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
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val THEMES = """Software\Microsoft\Windows\CurrentVersion\Themes"""
private const val PERSONALIZE = """$THEMES\Personalize"""
private const val SHELL_VALUE = "SystemUsesLightTheme"
private const val APPS_VALUE = "AppsUseLightTheme"
private const val UNSET = "unset"
// In the journal while settings_windows_mode.ps1 may have a Settings running: "<pid>\t<start time>", or "unknown".
private const val SETTINGS_PROCESS = "settings-process"
private const val WM_SETTINGCHANGE = 0x001A
private const val LIGHT_SCHEME = "BreezeLight"
private const val DARK_SCHEME = "BreezeDark"

private val isWindows = System.getProperty("os.name", "").lowercase(Locale.ROOT).contains("win")

/**
 * `shelltheme` (opt-in, not in `all`): `shellTheme` and `systemTheme` follow a live change of the desktop's colour
 * preference.
 *
 * - Windows: `SystemUsesLightTheme` (the taskbar's and Start's scheme) is flipped in the registry and the window is
 *   sent the `ImmersiveColorSet` setting change that Windows' Settings sends with it: `shellTheme` follows, while
 *   `systemTheme` (`AppsUseLightTheme`) stays. It changes that value of the account it runs in for a moment, so run it
 *   on a test machine or account. The suite runs only while the value is a `REG_DWORD` or unset; any other value, or
 *   one it can't read, fails the suite before anything is changed. Before the change the suite saves the value (its
 *   type and data) in a journal ([ShellThemeJournal]), sets it back exactly at its end, however the suite ends, and
 *   deletes the journal. A run that is killed before that leaves the journal behind: `shelltheme-restore`, which
 *   `scripts/run_harness_suite.ps1` runs after every `shelltheme` run, and the next run put the value back from it.
 * - Linux (KDE Plasma): changes nothing of the account. The check runs in a session of its own ([runLinuxShellTheme]):
 *   a private D-Bus session bus with its own XDG Desktop Portal and KDE portal backend, over a disposable home and XDG
 *   directories that start from a copy of the account's `kdeglobals`. There `plasma-apply-colorscheme` switches
 *   between Breeze Light and Breeze Dark, and the portal's `SettingChanged` for `color-scheme` reaches `systemTheme`,
 *   `shellTheme` and `isSystemInDarkTheme()`. The suite checks that the account's own colour files (`kdeglobals`,
 *   `gtkrc`, `gtkrc-2.0`, `Trolltech.conf` and the GTK settings Plasma writes) are byte for byte as before.
 *
 * Runs hold a per-account lock ([ShellThemeLock]) from before they look for a journal until they have deleted theirs:
 * a second run, `shelltheme-restore` or `shelltheme-settings` refuses to start while one holds it.
 */
internal fun runShellThemeSuite() = ShellThemeLock.hold {
    if (isWindows) {
        restoreShellThemeLeftover()
        runWindowsShellTheme()
    } else {
        runLinuxShellTheme()
    }
}

/** `shelltheme-restore`: puts back the setting a killed `shelltheme` run left changed, from its journal. */
internal fun runShellThemeRestore() = ShellThemeLock.hold {
    if (!isWindows) {
        println("[shelltheme-restore] nothing to restore: the Linux run changes only a session of its own")
    } else if (!restoreShellThemeLeftover()) {
        println("[shelltheme-restore] no journal at ${ShellThemeJournal.dir}: nothing to restore")
    }
}

/** Puts back what the journal of a `shelltheme` run that didn't finish holds; false when there is none. */
private fun restoreShellThemeLeftover(): Boolean {
    if (!ShellThemeJournal.exists()) return false
    println("[shelltheme] a journal from a run that didn't finish is at ${ShellThemeJournal.dir}: putting its setting back")
    val kept = "the journal at ${ShellThemeJournal.dir} is kept"
    val saved = checkNotNull(ShellThemeJournal.read(SHELL_VALUE)) { "[shelltheme] the journal lacks $SHELL_VALUE: $kept" }.decodeToString()
    val original = runCatching { parseShellValue(saved) }.getOrElse { throw IllegalStateException("[shelltheme] the journal's $SHELL_VALUE '$saved' isn't a registry value: $kept", it) }
    check(original == null || original.isDword) { "[shelltheme] the journal's $SHELL_VALUE is $original, not a REG_DWORD or unset: $kept" }
    putBackShellValue(original)
    return true
}

// Windows

@OptIn(UnsafeNativeHandleApi::class)
private fun runWindowsShellTheme() {
    println("[shelltheme] Testing that shellTheme follows SystemUsesLightTheme live, apart from systemTheme...")
    val original = journalShellValue()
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

/**
 * `shelltheme-settings` (Windows, opt-in, not in `all`; a test machine or account only): Windows' own Settings app
 * changes the shell's scheme. `scripts/settings_windows_mode.ps1` drives Settings > Personalization > Colors through UI
 * Automation and sets only "Choose your default Windows mode", to the other scheme and back; nothing is sent to the
 * window. A passive trace of the window's messages ([Win32MessageTrace]) shows what Settings broadcast, and
 * `shellTheme` must follow while `systemTheme` and `AppsUseLightTheme` stay. The original `SystemUsesLightTheme` is
 * saved in the same journal as `shelltheme`'s and put back exactly at the end, with what Settings is known to change
 * besides and `AppsUseLightTheme` ([SettingsSideEffects]: opening its Colors page makes it save the current theme as
 * `Custom.theme` and point `CurrentTheme` there). The script refuses to start while Settings is running, and closes
 * or stops only the Settings it started.
 */
@OptIn(UnsafeNativeHandleApi::class)
internal fun runShellThemeSettingsSuite() = ShellThemeLock.hold {
    check(isWindows) { "shelltheme-settings is Windows' Settings app" }
    restoreShellThemeLeftover()
    println("[shelltheme-settings] Testing that shellTheme follows Settings' \"Choose your default Windows mode\"...")
    val script = Path.of("scripts", "settings_windows_mode.ps1").toAbsolutePath()
    check(Files.isRegularFile(script)) { "$script is missing: run from the repository's root" }
    val original = journalShellValue(withSettingsSideEffects = true)
    val apps = Win32Registry.read(PERSONALIZE, APPS_VALUE)
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp shell theme (Settings)")
    val failure = AtomicReference<String?>("the suite didn't run")
    try {
        runDirectCompositionWindow(
            state = state,
            config = DirectCompositionConfig(title = state.title, widthDp = 480, heightDp = 320),
            onCloseRequest = { state.close() },
        ) {
            Box(Modifier.fillMaxSize())
            LaunchedEffect(Unit) {
                val trace = Win32MessageTrace.install(hwnd)
                try {
                    val start = state.shellTheme
                    val appsTheme = state.systemTheme
                    val (mode, want) = if (start == WindowSystemTheme.Dark) "Light" to WindowSystemTheme.Light else "Dark" to WindowSystemTheme.Dark
                    val back = if (start == WindowSystemTheme.Dark) "Dark" else "Light"
                    for ((step, expected) in listOf(mode to want, back to (if (start == WindowSystemTheme.Unknown) WindowSystemTheme.Light else start))) {
                        trace.messages.clear()
                        val out = withContext(Dispatchers.IO) { setWindowsModeInSettings(script, step) }
                        out.lineSequence().filter { it.isNotBlank() }.forEach { println("  [settings] $it") }
                        check(awaitThemes(state, shell = expected, tries = 200)) {
                            "shellTheme ${state.shellTheme} after Settings set the Windows mode to $step, want $expected; the window received ${trace.messages.toList()}"
                        }
                        delay(500L)
                        val received = trace.messages.toList()
                        println("[shelltheme-settings] Windows mode $step: $SHELL_VALUE ${Win32Registry.read(PERSONALIZE, SHELL_VALUE) ?: UNSET} -> shellTheme=${state.shellTheme}, systemTheme=${state.systemTheme}")
                        println("[shelltheme-settings] the window received: ${received.joinToString()}")
                        check(received.any { it.name == "WM_SETTINGCHANGE" && it.text == "ImmersiveColorSet" }) {
                            "the window received no WM_SETTINGCHANGE \"ImmersiveColorSet\" from Settings: $received"
                        }
                        check(state.systemTheme == appsTheme) { "systemTheme moved to ${state.systemTheme} with the Windows mode alone" }
                        check(Win32Registry.read(PERSONALIZE, APPS_VALUE) == apps) { "$APPS_VALUE changed: Settings changed more than the Windows mode" }
                    }
                    failure.set(null)
                } catch (e: Throwable) {
                    failure.set(e.message ?: e.toString())
                } finally {
                    trace.close()
                    state.close()
                }
            }
        }
    } finally {
        putBackShellValue(original)
    }
    failure.get()?.let { error("[shelltheme-settings] failed: $it") }
    println("[shelltheme-settings] PASSED")
}

/** Runs the UI Automation script that sets Settings' "Choose your default Windows mode" to [mode]; its output. */
private fun setWindowsModeInSettings(script: Path, mode: String): String {
    val marker = ShellThemeJournal.dir.resolve(SETTINGS_PROCESS).toString()
    val r = runCommand(listOf("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script.toString(), "-Mode", mode, "-Marker", marker), timeoutSeconds = 90L)
    check(r.exitCode == 0) { "settings_windows_mode.ps1 -Mode $mode failed (exit ${r.exitCode}):\n${r.output}" }
    return r.output
}

/**
 * Reads [SHELL_VALUE], refusing anything but a REG_DWORD or unset, and saves it in the journal before any change, with
 * [SettingsSideEffects] for a run that opens Settings.
 */
private fun journalShellValue(withSettingsSideEffects: Boolean = false): RegistryValue? {
    val original = Win32Registry.read(PERSONALIZE, SHELL_VALUE)
    check(original == null || original.isDword) {
        "[shelltheme] refusing to run: $SHELL_VALUE is $original, not a REG_DWORD or unset; nothing was changed"
    }
    println("[shelltheme] $SHELL_VALUE is ${original ?: UNSET}")
    ShellThemeJournal.save(buildMap {
        put(SHELL_VALUE, (original?.serialize() ?: UNSET).encodeToByteArray())
        if (withSettingsSideEffects) putAll(SettingsSideEffects.save())
    })
    return original
}

/**
 * What Settings > Personalization > Colors is known to change besides the mode it is asked to set, and what the run
 * must leave as it is, saved and put back:
 * - Themes' `CurrentTheme` and Themes\HighContrast's `Pre-High Contrast Scheme` values (their type and data, or
 *   absence), which opening the page points at the `Custom.theme` it saves;
 * - that `Custom.theme` under `%LOCALAPPDATA%\Microsoft\Windows\Themes` (content and modification time, or absence);
 * - `AppsUseLightTheme`, which the run checks Settings leaves alone, put back should UI Automation change it after all.
 * Nothing else under Themes is touched: a change there is reported and left as it is.
 */
private object SettingsSideEffects {
    // (key under HKCU, value name)
    private val registryValues = listOf(
        THEMES to "CurrentTheme",
        "$THEMES\\HighContrast" to "Pre-High Contrast Scheme",
        PERSONALIZE to APPS_VALUE,
    )
    private val dir: Path by lazy { Path.of(checkNotNull(System.getenv("LOCALAPPDATA")) { "LOCALAPPDATA is unset" }, "Microsoft", "Windows", "Themes") }
    private const val CUSTOM_THEME = "Custom.theme"
    // Its modification time, or UNSET; and its content.
    private const val CUSTOM_TIME = "themes-custom-time"
    private const val CUSTOM_BYTES = "themes-custom"
    // The other files under Themes, for the report: "<relative path>\t<size>\t<modification time>" lines.
    private const val OTHERS = "themes-others"
    // 0.4.0's journal: the whole Themes folder, a "f<i>\t<relative path>\t<modification time>" line per file (and
    // "d\t<relative path>" per directory), each file's content in "themes-files-<i>".
    private const val OLD_FILES = "themes-files"

    fun save(): Map<String, ByteArray> = buildMap {
        for ((key, name) in registryValues) put(journalName(key, name), (Win32Registry.read(key, name)?.serialize() ?: UNSET).encodeToByteArray())
        val custom = dir.resolve(CUSTOM_THEME)
        if (Files.isRegularFile(custom)) {
            put(CUSTOM_TIME, Files.getLastModifiedTime(custom).toInstant().toString().encodeToByteArray())
            put(CUSTOM_BYTES, Files.readAllBytes(custom))
        } else {
            put(CUSTOM_TIME, UNSET.encodeToByteArray())
        }
        put(OTHERS, othersManifest().encodeToByteArray())
    }

    /**
     * What the journal saved of Settings' side effects, decoded and checked whole: null when the journal has none of
     * it (a `shelltheme` run's). Fails for a journal it can't read in full, an unknown or incomplete form, a value or
     * time it can't parse: the caller then changes nothing, and the journal stays where it is.
     */
    fun decode(): Saved? {
        // A `shelltheme` run's journal holds the shell value alone; anything more is Settings' and must be whole.
        if ((ShellThemeJournal.names() - SHELL_VALUE - SETTINGS_PROCESS).isEmpty()) return null
        val kept = "the journal at ${ShellThemeJournal.dir} is kept"
        val current = ShellThemeJournal.read(CUSTOM_TIME) != null
        val legacy = !current && ShellThemeJournal.read(OLD_FILES) != null
        check(current || legacy) {
            "[shelltheme] the journal holds no $CUSTOM_THEME in a form this version reads: $kept; restore it with the version that wrote it"
        }
        val registry = registryValues.mapNotNull { (key, name) ->
            val bytes = ShellThemeJournal.read(journalName(key, name))
            // 0.4.0 saved no AppsUseLightTheme.
            if (bytes == null && legacy && name == APPS_VALUE) return@mapNotNull null
            val saved = checkNotNull(bytes) { "[shelltheme] the journal lacks ${journalName(key, name)}: $kept" }.decodeToString()
            val value = runCatching { parseShellValue(saved) }.getOrElse { throw IllegalStateException("[shelltheme] the journal's ${journalName(key, name)} '$saved' isn't a registry value: $kept", it) }
            Triple(key, name, value)
        }
        val (time, bytes) = if (current) savedCustomTheme(kept) else legacyCustomTheme(kept)
        val fileTime = time?.let {
            runCatching { FileTime.from(Instant.parse(it)) }.getOrElse { e -> throw IllegalStateException("[shelltheme] the journal's $CUSTOM_THEME time '$time' isn't a time: $kept", e) }
        }
        return Saved(registry, fileTime, bytes, ShellThemeJournal.read(OTHERS)?.decodeToString()?.let(::entries))
    }

    /** A journal's side effects, as [decode] read them: `Custom.theme`'s time and content, both null when it was absent. */
    class Saved(
        val registry: List<Triple<String, String, RegistryValue?>>,
        val customTime: FileTime?,
        val customBytes: ByteArray?,
        val others: Map<String, String>?,
    )

    /**
     * Puts back [saved], and keeps doing so until nothing has changed for 5 s: Windows writes some of it
     * (`Pre-High Contrast Scheme`) a while after Settings has closed. Then reports what changed under Themes besides
     * `Custom.theme`, which it leaves as it is.
     */
    fun restore(saved: Saved) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60L)
        var quiet = 0
        var round = 0
        while (quiet < 5) {
            check(System.nanoTime() < deadline) { "[shelltheme] Settings' side effects kept changing for 60 s" }
            val putBack = putBackOnce(saved)
            if (putBack.isEmpty()) {
                quiet++
            } else {
                quiet = 0
                println("[shelltheme] put back${if (round > 0) " again (written after Settings closed)" else ""}: ${putBack.joinToString()}")
            }
            round++
            Thread.sleep(1000L)
        }
        println("[shelltheme] ${saved.registry.joinToString { "${it.first.substringAfterLast("CurrentVersion\\")}\\${it.second}" }} and ${dir.resolve(CUSTOM_THEME)} are as saved, unchanged for 5 s")
        val before = saved.others ?: return
        val after = entries(othersManifest())
        val changed = (before.keys + after.keys).filter { before[it] != after[it] }.sorted()
        if (changed.isNotEmpty()) {
            println("[shelltheme] changed under $dir during the run, not a known Settings side effect, left as it is: ${changed.joinToString()}")
        }
    }

    /** The files under Themes but `Custom.theme`, one `<relative path>\t<size>\t<modification time>` line each. */
    private fun othersManifest(): String {
        if (!Files.isDirectory(dir)) return ""
        return Files.walk(dir).use { paths ->
            paths.filter { Files.isRegularFile(it) && it != dir.resolve(CUSTOM_THEME) }.sorted().toList()
        }.joinToString("") { "${dir.relativize(it)}\t${Files.size(it)}\t${Files.getLastModifiedTime(it).toInstant()}\n" }
    }

    private fun entries(manifest: String): Map<String, String> =
        manifest.lineSequence().filter { it.isNotEmpty() }.associate { it.substringBefore('\t') to it.substringAfter('\t') }

    /** 0.4.1's `Custom.theme`: its modification time and content, or both null when it was absent. */
    private fun savedCustomTheme(kept: String): Pair<String?, ByteArray?> {
        val time = checkNotNull(ShellThemeJournal.read(CUSTOM_TIME)).decodeToString()
        if (time == UNSET) return null to null
        return time to checkNotNull(ShellThemeJournal.read(CUSTOM_BYTES)) { "[shelltheme] the journal lacks $CUSTOM_THEME's content: $kept" }
    }

    /**
     * 0.4.0's `Custom.theme`, from its manifest of the whole Themes folder ([OLD_FILES]), or both null when it lists
     * none. The manifest has the name as the folder spelt it; Windows matches file names regardless of case, so
     * `custom.theme` is the same file. Every line must be one 0.4.0 wrote, and at most one may name `Custom.theme` in
     * any case: two are a case-sensitive folder's distinct files, which one `Custom.theme` can't put back.
     */
    private fun legacyCustomTheme(kept: String): Pair<String?, ByteArray?> {
        val manifest = checkNotNull(ShellThemeJournal.read(OLD_FILES)).decodeToString()
        val custom = manifest.lineSequence().filter { it.isNotEmpty() }.map { line ->
            val f = line.split('\t')
            val ok = (f.size == 2 && f[0] == "d" && f[1].isNotEmpty()) ||
                (f.size == 3 && f[0].length > 1 && f[0][0] == 'f' && f[0].substring(1).all(Char::isDigit) && f[1].isNotEmpty() &&
                    runCatching { Instant.parse(f[2]) }.isSuccess)
            check(ok) { "[shelltheme] the 0.4.0 journal's manifest has a line it didn't write, '$line': $kept" }
            f
        }.filter { it[0] != "d" && it[1].equals(CUSTOM_THEME, ignoreCase = true) }.toList()
        check(custom.size <= 1) {
            "[shelltheme] the 0.4.0 journal lists ${custom.joinToString { it[1] }}, distinct files of a case-sensitive folder, which this version doesn't put back: $kept"
        }
        val entry = custom.firstOrNull() ?: return null to null
        val bytes = checkNotNull(ShellThemeJournal.read("$OLD_FILES-${entry[0].removePrefix("f")}")) { "[shelltheme] the 0.4.0 journal lacks ${entry[1]}'s content: $kept" }
        return entry[2] to bytes
    }

    private fun journalName(key: String, name: String) = "${key.substringAfterLast("CurrentVersion\\").replace('\\', '.')}.$name"

    /** One pass of [restore]: what it had to put back. */
    private fun putBackOnce(saved: Saved): List<String> {
        val putBack = mutableListOf<String>()
        for ((key, name, value) in saved.registry) {
            val now = Win32Registry.read(key, name)
            if (now != value) {
                Win32Registry.set(key, name, value)
                putBack.add("${key.substringAfterLast("CurrentVersion\\")}\\$name (was ${now ?: UNSET})")
            }
        }
        val path = dir.resolve(CUSTOM_THEME)
        val bytes = saved.customBytes
        if (bytes == null) {
            if (Files.deleteIfExists(path)) putBack.add("deleted $path")
        } else {
            if (!Files.isRegularFile(path) || !(Files.readAllBytes(path) contentEquals bytes)) {
                Files.createDirectories(path.parent)
                Files.write(path, bytes)
                putBack.add(path.toString())
            }
            val time = checkNotNull(saved.customTime)
            if (Files.getLastModifiedTime(path) != time) Files.setLastModifiedTime(path, time)
        }
        return putBack
    }
}

private fun shellThemeOf(value: RegistryValue?): WindowSystemTheme = when {
    value == null -> WindowSystemTheme.Unknown
    value.dword == 0 -> WindowSystemTheme.Dark
    else -> WindowSystemTheme.Light
}

private fun parseShellValue(saved: String): RegistryValue? = if (saved == UNSET) null else RegistryValue.parse(saved)

/**
 * Sets [SHELL_VALUE] to [original] (its type and data, or unset) unless it already is, and what else the journal
 * holds ([SettingsSideEffects]), then deletes the journal.
 */
private fun putBackShellValue(original: RegistryValue?) {
    // Nothing is put back while the Settings a run drove may still write, and the whole journal is read and checked
    // first.
    checkSettingsGone()
    val sideEffects = SettingsSideEffects.decode()
    if (Win32Registry.read(PERSONALIZE, SHELL_VALUE) != original) Win32Registry.set(PERSONALIZE, SHELL_VALUE, original)
    sideEffects?.let(SettingsSideEffects::restore)
    ShellThemeJournal.delete()
    println("[shelltheme] $SHELL_VALUE is ${original ?: UNSET}, as it was")
}

/**
 * Fails, keeping the journal, while the Settings that settings_windows_mode.ps1 recorded in it ([SETTINGS_PROCESS]) may
 * still run: the same process (its ID and start time), or for "unknown" any Settings. The script removes the record
 * once its Settings has ended.
 */
private fun checkSettingsGone() {
    val record = ShellThemeJournal.read(SETTINGS_PROCESS)?.decodeToString()?.trim() ?: return
    val kept = "the journal at ${ShellThemeJournal.dir} is kept; run shelltheme-restore once it has ended"
    val live = if (record == "unknown") {
        ProcessHandle.allProcesses().filter { p ->
            p.info().command().map { it.substringAfterLast('\\').equals("SystemSettings.exe", ignoreCase = true) }.orElse(false)
        }.toList()
    } else {
        val f = record.split('\t')
        val pid = f.getOrNull(0)?.toLongOrNull()
        val start = f.getOrNull(1)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        check(f.size == 2 && pid != null && start != null) { "[shelltheme] the journal's $SETTINGS_PROCESS '$record' isn't a process: $kept" }
        // A process whose start time can't be read counts as the same one.
        listOfNotNull(ProcessHandle.of(pid).orElse(null)?.takeIf { p ->
            p.isAlive && p.info().startInstant().map { Duration.between(it, start).abs() < Duration.ofSeconds(2) }.orElse(true)
        })
    }
    check(live.isEmpty()) {
        "[shelltheme] the Settings a run drove ($record) is still running (pid ${live.joinToString { it.pid().toString() }}), and may write what the journal would put back: nothing was put back, $kept"
    }
}

/** What Windows sends every top-level window as the colour settings change. */
private fun notifyImmersiveColorSet(hwnd: Long) = Arena.ofConfined().use { a ->
    val area = a.allocateFrom("ImmersiveColorSet", Charsets.UTF_16LE)
    Win32TestBridge.sendMessage(hwnd, WM_SETTINGCHANGE, 0L, area.address())
}

// Linux (KDE Plasma)

/**
 * Runs [runShellThemeSession] in a child JVM inside a session of its own, so nothing of the account changes:
 * - `unshare --user --map-current-user --pid --fork --kill-child`: a PID namespace, so whatever the session starts
 *   (the portal, its backends, the bus) dies with it, a killed run included;
 * - `dbus-run-session`: a private session bus, where xdg-desktop-portal and xdg-desktop-portal-kde are D-Bus
 *   activated (Qt offscreen, with KDE's platform theme, which reads the palette from `kdeglobals`);
 * - a disposable `HOME`, `XDG_CONFIG_HOME`, `XDG_DATA_HOME`, `XDG_CACHE_HOME`, `XDG_STATE_HOME` and
 *   `XDG_RUNTIME_DIR`, the config starting from a copy of the account's `kdeglobals`. `plasma-apply-colorscheme`'s
 *   writes (`kdeglobals`, and through `runRdb` `gtkrc`, `gtkrc-2.0` and `Trolltech.conf`) land there.
 * The window reaches the compositor through `WAYLAND_DISPLAY` as an absolute path.
 */
private fun runLinuxShellTheme() {
    println("[shelltheme] Testing that systemTheme, shellTheme and isSystemInDarkTheme() follow a real portal colour-scheme change, in a session of its own...")
    val account = AccountColourFiles.snapshot()
    val runtime = checkNotNull(System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }) { "XDG_RUNTIME_DIR is unset" }
    val display = checkNotNull(System.getenv("WAYLAND_DISPLAY")?.takeIf { it.isNotBlank() }) { "WAYLAND_DISPLAY is unset" }
    val root = sessionRoot(runtime)
    deleteKilledSessions(root)
    // A directory of the session's own, made new (a name no one can have taken), marked as the suite's at once.
    val session = Files.createTempDirectory(root, SESSION_PREFIX, PRIVATE)
    Files.createFile(session.resolve(SESSION_MARKER))
    println("[shelltheme] the session's directory is $session")
    try {
        val home = session.resolve("home")
        val config = home.resolve(".config")
        val sessionRuntime = session.resolve("run")
        Files.createDirectories(config)
        Files.createDirectories(sessionRuntime, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        AccountColourFiles.kdeglobals()?.let { Files.copy(it, config.resolve("kdeglobals"), StandardCopyOption.COPY_ATTRIBUTES) }
        val environment = buildMap {
            put("PATH", System.getenv("PATH") ?: "/usr/bin:/bin")
            put("LANG", "C.UTF-8")
            put("HOME", home.toString())
            put("XDG_CONFIG_HOME", config.toString())
            put("XDG_DATA_HOME", home.resolve(".local/share").toString())
            put("XDG_CACHE_HOME", home.resolve(".cache").toString())
            put("XDG_STATE_HOME", home.resolve(".local/state").toString())
            put("XDG_RUNTIME_DIR", sessionRuntime.toString())
            put("XDG_DATA_DIRS", System.getenv("XDG_DATA_DIRS")?.takeIf { it.isNotBlank() } ?: "/usr/local/share:/usr/share")
            put("XDG_CONFIG_DIRS", System.getenv("XDG_CONFIG_DIRS")?.takeIf { it.isNotBlank() } ?: "/etc/xdg")
            put("XDG_CURRENT_DESKTOP", "KDE")
            put("XDG_SESSION_TYPE", "wayland")
            put("KDE_FULL_SESSION", "true")
            put("KDE_SESSION_VERSION", "6")
            put("QT_QPA_PLATFORM", "offscreen")
            put("QT_QPA_PLATFORMTHEME", "kde")
            put("WAYLAND_DISPLAY", if (display.startsWith("/")) display else Path.of(runtime, display).toString())
        }
        val r = runSubprocess(
            mainClass = "dev.composedcomp.harness.HarnessMainKt",
            extraJvmArgs = emptyList(),
            appArgs = listOf("shelltheme-session"),
            timeoutSeconds = 180L,
            wrapper = listOf("unshare", "--user", "--map-current-user", "--pid", "--fork", "--kill-child", "dbus-run-session", "--"),
            environment = environment,
        )
        r.output.lineSequence().filter { it.startsWith("[shelltheme") }.forEach { println("  $it") }
        check(r.exitCode == 0) { "[shelltheme] the session's run failed (exit ${r.exitCode}):\n${r.output.takeLast(3000)}" }
    } finally {
        deleteTree(session)
        val changed = AccountColourFiles.changedSince(account)
        check(changed.isEmpty()) { "[shelltheme] the account's colour files changed during the run: $changed" }
        println("[shelltheme] the account's ${account.size} colour files are byte for byte as before (${account.count { it.value != null }} present, the rest absent)")
    }
    println("[shelltheme] PASSED")
}

private const val SESSION_PREFIX = "session-"
private const val SESSION_MARKER = ".compose-dcomp-shelltheme-session"
private val PRIVATE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

/**
 * The root of the sessions: `$XDG_RUNTIME_DIR/compose-dcomp-shelltheme`, beside [ShellThemeLock]'s file, so the lock
 * covers it; a directory of this account's own, private to it, never a link.
 */
private fun sessionRoot(runtime: String): Path {
    val root = Path.of(runtime, "compose-dcomp-shelltheme")
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(root, PRIVATE)
    val me = root.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
    check(
        Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) && Files.getOwner(root, LinkOption.NOFOLLOW_LINKS) == me &&
            PosixFilePermissions.toString(Files.getPosixFilePermissions(root, LinkOption.NOFOLLOW_LINKS)) == "rwx------",
    ) { "[shelltheme] refusing to run: $root isn't a private directory of this account; nothing was changed" }
    return root
}

/**
 * Deletes the session directories of runs that were killed (their processes died with their PID namespaces): only
 * directories under [root] that carry the suite's marker, never through a link. Runs hold [ShellThemeLock], so none
 * of them is a live run's. Anything else there is left as it is.
 */
private fun deleteKilledSessions(root: Path) {
    val entries = Files.newDirectoryStream(root).use { it.toList() }
    for (entry in entries) {
        val ours = entry.fileName.toString().startsWith(SESSION_PREFIX) && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) &&
            Files.isRegularFile(entry.resolve(SESSION_MARKER), LinkOption.NOFOLLOW_LINKS)
        if (ours) {
            println("[shelltheme] deleting a killed run's session directory, $entry")
            deleteTree(entry)
        } else {
            println("[shelltheme] left as it is under $root, not a session of this suite's: ${entry.fileName}")
        }
    }
}

/** `shelltheme-session`: the Linux check proper, in the session [runLinuxShellTheme] made for it. */
internal fun runShellThemeSession() {
    // Ends with the run that started it: its stdin is a pipe from that JVM, which closes when it ends, however it ends,
    // and this JVM's end ends the session (dbus-run-session, the PID namespace's first process).
    Thread({
        System.`in`.readAllBytes()
        Runtime.getRuntime().halt(3)
    }, "shelltheme-parent-watch").apply { isDaemon = true }.start()
    check(System.getenv("XDG_CONFIG_HOME")?.contains("compose-dcomp-shelltheme") == true) {
        "shelltheme-session runs only in the session the shelltheme suite makes for it"
    }
    val schemes = colorSchemes()
    val original = checkNotNull(schemes.current) { "[shelltheme] plasma-apply-colorscheme names no current colour scheme" }
    check(LIGHT_SCHEME in schemes.all && DARK_SCHEME in schemes.all) { "[shelltheme] $LIGHT_SCHEME or $DARK_SCHEME isn't installed (${schemes.all})" }
    println("[shelltheme] the session's colour scheme is $original")
    val state = DirectCompositionWindowState(initialTitle = "compose-dcomp shell theme")
    val composedDark = AtomicReference<Boolean?>(null)
    val failure = AtomicReference<String?>("the suite didn't run")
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
                // The portal's first read is asynchronous, and the portal is D-Bus activated on it.
                repeat(200) { if (state.systemTheme == WindowSystemTheme.Unknown) delay(50L) }
                val start = state.systemTheme
                check(start != WindowSystemTheme.Unknown) { "the portal reports no colour-scheme preference (systemTheme Unknown)" }
                check(state.shellTheme == start) { "shellTheme ${state.shellTheme} at start, systemTheme $start" }
                val (target, want) = if (start == WindowSystemTheme.Dark) LIGHT_SCHEME to WindowSystemTheme.Light else DARK_SCHEME to WindowSystemTheme.Dark
                for ((scheme, expected) in listOf(target to want, original to start)) {
                    withContext(Dispatchers.IO) { plasmaApplyColorScheme(scheme) }
                    check(awaitThemes(state, shell = expected, system = expected, composedDark = composedDark, tries = 200)) {
                        "after $scheme: systemTheme ${state.systemTheme}, shellTheme ${state.shellTheme}, isSystemInDarkTheme() ${composedDark.get()}; want $expected"
                    }
                    println("[shelltheme] $scheme -> systemTheme=${state.systemTheme}, shellTheme=${state.shellTheme}, isSystemInDarkTheme()=${composedDark.get()}")
                }
                failure.set(null)
            } catch (e: Throwable) {
                failure.set(e.message ?: e.toString())
            } finally {
                state.close()
            }
        }
    }
    failure.get()?.let { error("[shelltheme] failed: $it") }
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
    val r = runCommand(listOf("plasma-apply-colorscheme", arg), timeoutSeconds = 30L, environment = mapOf("QT_QPA_PLATFORM" to "offscreen"))
    check(r.exitCode == 0) { "plasma-apply-colorscheme $arg failed (exit ${r.exitCode}): ${r.output}" }
    return r.output
}

/**
 * The account's files a Plasma colour-scheme change writes: `kdeglobals`; `runRdb`'s `gtkrc`, `gtkrc-2.0` and the Qt
 * palette's `Trolltech.conf`; and the GTK settings KDE's GTK integration keeps in step with them. Each is compared by
 * content, permissions and modification time, absence included.
 */
private object AccountColourFiles {
    private val home: Path = Path.of(System.getProperty("user.home"))
    private val config: Path = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: home.resolve(".config")
    private val paths: List<Path> = listOf(
        "kdeglobals", "gtkrc", "gtkrc-2.0", "Trolltech.conf",
        "gtk-3.0/settings.ini", "gtk-3.0/gtk.css", "gtk-3.0/colors.css",
        "gtk-4.0/settings.ini", "gtk-4.0/gtk.css", "gtk-4.0/colors.css",
        "xsettingsd/xsettingsd.conf", "dconf/user",
    ).map { config.resolve(it) } + home.resolve(".gtkrc-2.0")

    fun kdeglobals(): Path? = config.resolve("kdeglobals").takeIf { Files.isRegularFile(it) }

    fun snapshot(): Map<Path, SavedFile?> = paths.associateWith { SavedFile.of(it) }

    fun changedSince(before: Map<Path, SavedFile?>): List<String> = before.mapNotNull { (path, saved) ->
        val now = SavedFile.of(path)
        when {
            saved == null && now == null -> null
            saved == null -> "$path was created"
            now == null -> "$path was deleted"
            !(saved.bytes contentEquals now.bytes) -> "$path's content changed"
            saved.attributes() != now.attributes() -> "$path's mode or time changed (${saved.attributes()} -> ${now.attributes()})"
            else -> null
        }
    }
}

/** A file's content, permissions and modification time. */
private class SavedFile(val bytes: ByteArray, val mode: String, val modifiedNanos: Long) {
    fun attributes(): String = "$mode $modifiedNanos"

    companion object {
        fun of(path: Path): SavedFile? = if (!Files.exists(path)) null else SavedFile(
            Files.readAllBytes(path),
            PosixFilePermissions.toString(Files.getPosixFilePermissions(path)),
            Files.getLastModifiedTime(path).to(TimeUnit.NANOSECONDS),
        )
    }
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

private fun deleteTree(path: Path) {
    if (!Files.exists(path)) return
    Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
}

/**
 * The account's lock on the theme suites: an OS file lock (`LockFileEx`, `fcntl`), released when its process ends
 * however it ends, on `%LOCALAPPDATA%\compose-dcomp\shelltheme.lock` or `$XDG_RUNTIME_DIR/compose-dcomp-shelltheme.lock`.
 * A run holds it from before it looks for a leftover journal until it has deleted its own, so no other run or restore
 * can take a journal that a live run still owns.
 */
private object ShellThemeLock {
    private val file: Path = if (isWindows) {
        Path.of(checkNotNull(System.getenv("LOCALAPPDATA")) { "LOCALAPPDATA is unset" }, "compose-dcomp", "shelltheme.lock")
    } else {
        Path.of(checkNotNull(System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }) { "XDG_RUNTIME_DIR is unset" }, "compose-dcomp-shelltheme.lock")
    }

    fun <T> hold(block: () -> T): T {
        Files.createDirectories(file.parent)
        FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock: FileLock = channel.tryLock()
                ?: error("[shelltheme] refusing to run: another shelltheme run holds $file; nothing was changed")
            lock.use { return block() }
        }
    }
}

/**
 * The original setting a Windows `shelltheme` run changes, saved before it changes it: a directory of one file per item,
 * written whole and moved into place, under `%LOCALAPPDATA%\compose-dcomp`, outside any checkout, so whichever run comes
 * next finds it.
 */
private object ShellThemeJournal {
    val dir: Path by lazy {
        Path.of(checkNotNull(System.getenv("LOCALAPPDATA")) { "LOCALAPPDATA is unset" }, "compose-dcomp", "shelltheme-journal")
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

    fun names(): Set<String> = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList().toSet() }

    fun read(name: String): ByteArray? = dir.resolve(name).takeIf { Files.isRegularFile(it) }?.let(Files::readAllBytes)

    fun delete() = deleteTree(dir)
}
