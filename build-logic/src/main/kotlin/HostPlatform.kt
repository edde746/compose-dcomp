/** The machine running the build. macOS can build and unit-test the Kotlin modules, but has no native host. */
object HostPlatform {
    val os: String = System.getProperty("os.name").let {
        when {
            it.startsWith("Windows") -> "windows"
            it.startsWith("Mac") -> "macos"
            else -> "linux"
        }
    }
    val arch: String = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x64"

    /** Name of `lib` (`dcomp_host` or `dcomp_testkit`) as built by the scripts into `native/build/<arch>/`. */
    fun nativeLibrary(lib: String): String = if (os == "windows") "$lib.dll" else "lib$lib.so"
}
