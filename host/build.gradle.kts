import org.gradle.jvm.tasks.Jar
import java.util.Locale

plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.vanniktech.maven.publish")
}

kotlin {
    jvmToolchain(25)
    explicitApi()
}

val hostOsTag: String = run {
    val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
    when {
        os.contains("win") -> "windows"
        os.contains("linux") -> "linux"
        else -> "windows"
    }
}

val hostCpuTag: String = run {
    val arch = System.getProperty("os.arch", "amd64").lowercase(Locale.ROOT)
    if (arch.contains("aarch64") || arch.contains("arm64")) "arm64" else "x64"
}

val hostArchTag: String = "$hostOsTag-$hostCpuTag"

val skikoRuntimeArtifact: String =
    "org.jetbrains.skiko:skiko-awt-runtime-$hostArchTag:0.156.1"

val shimsOnly = configurations.create("shimsOnly") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

// The last ABI-4 release's host jar, whose native library nativeSmokeTest loads to see the ABI mismatch.
val abi4Host = configurations.create("abi4Host") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    // Shims MUST come before ui-desktop and foundation-desktop on the runtime classpath.
    api(project(":shims"))
    shimsOnly(project(":shims"))
    api("org.jetbrains.compose.runtime:runtime-desktop:1.13.0")
    api("org.jetbrains.compose.ui:ui-desktop:1.13.0")
    api("org.jetbrains.compose.foundation:foundation-desktop:1.13.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    // Keep the published POM OS-independent; consumers supply their platform's skiko-awt-runtime-<os>-<arch>.
    api("org.jetbrains.skiko:skiko-awt:0.156.1")
    // Already ui-desktop runtime dependencies (same versions); compiled against for the
    // per-window architecture owner and Escape back navigation.
    implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.11.0")
    implementation("org.jetbrains.androidx.navigationevent:navigationevent-compose:1.1.0")

    testImplementation(kotlin("test"))
    testImplementation(skikoRuntimeArtifact)
    abi4Host("dev.edde746:compose-dcomp-host:0.3.0")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        optIn.addAll(
            "androidx.compose.ui.InternalComposeUiApi",
            "androidx.compose.ui.ExperimentalComposeUiApi",
        )
    }
}

// Bundle prebuilt native libraries for all target OS/arch pairs (CI/release via -PprebuiltNativesDir=<dir>,
// or local native/prebuilt/), falling back to the local single-OS native/build/ output during development.
val prebuiltNativesDir = providers.gradleProperty("prebuiltNativesDir").orNull?.let(::file)
    ?: rootProject.file("native/prebuilt")
val nativeLibFileName = if (hostOsTag == "windows") "dcomp_host.dll" else "libdcomp_host.so"
val localNativeLibFile = rootProject.layout.projectDirectory.file("native/build/$nativeLibFileName")

tasks.named<Jar>("jar") {
    if (prebuiltNativesDir.isDirectory) {
        from(prebuiltNativesDir) {
            include("windows-x64/dcomp_host.dll")
            include("windows-arm64/dcomp_host.dll")
            include("linux-x64/libdcomp_host.so")
            include("linux-arm64/libdcomp_host.so")
            into("natives")
        }
    } else if (localNativeLibFile.asFile.isFile) {
        from(localNativeLibFile) {
            into("natives/$hostArchTag")
        }
    }
}

tasks.test {
    useJUnitPlatform()
    filter { excludeTestsMatching("dev.composedcomp.internal.NativeAbiSmokeTest") }
    inputs.files(shimsOnly)
    doFirst {
        val shimsFiles = shimsOnly.files
        val shimsPaths = shimsFiles.map { it.absolutePath }.toSet()
        val rest = classpath.files.filter { it.absolutePath !in shimsPaths }
        classpath = files(shimsFiles) + files(rest)
    }
}

val abi4Native = tasks.register<Sync>("abi4Native") {
    from({ zipTree(abi4Host.singleFile) }) {
        include("natives/$hostArchTag/$nativeLibFileName")
        eachFile { path = name }
    }
    includeEmptyDirs = false
    into(layout.buildDirectory.dir("abi4-native"))
}

// The staged host/native pair without a window, after the native library is built: the host jar with it bundled loads,
// answers ABI 5 and its ABI-5 exports, and the 0.3.0 release's library (ABI 4) fails with the explicit version mismatch.
tasks.register<Test>("nativeSmokeTest") {
    description = "Loads the host jar's bundled native library (built first) and an ABI-4 one, without a window."
    group = "verification"
    useJUnitPlatform()
    filter { includeTestsMatching("dev.composedcomp.internal.NativeAbiSmokeTest") }
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val jar = tasks.named<Jar>("jar")
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = files(shimsOnly) + sourceSets.test.get().output + files(jar) + configurations.testRuntimeClasspath.get()
    inputs.files(abi4Native)
    doFirst {
        systemProperty("compose.dcomp.smoke.abi4Native", abi4Native.get().destinationDir.resolve(nativeLibFileName).absolutePath)
        systemProperty("compose.dcomp.smoke.classpath", classpath.asPath)
    }
}

mavenPublishing {
    pom {
        name = "compose-dcomp-host"
        description = "Zero-AWT native window host for Compose Multiplatform (Skiko) on Windows (Win32 + DirectComposition + D3D12) and Linux Wayland (Wayland + EGL/GLES3 + wl_subsurface)."
    }
}
