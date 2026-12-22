plugins {
    id("dcomp.module")
    id("dcomp.publish")
}

kotlin {
    explicitApi()
}

// The last release with native ABI 4; nativeSmokeTest checks that its library is refused.
val abi4Host = configurations.create("abi4Host") {
    isCanBeConsumed = false
    isTransitive = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    api(project(":shims"))
    api(libs.compose.runtime)
    api(libs.compose.ui)
    api(libs.compose.foundation)
    api(libs.coroutines.core)
    // OS-independent on purpose: consumers add skiko-awt-runtime-<os>-<arch> for their platforms.
    api(libs.skiko.awt)
    // Per-window architecture owner and Escape as back navigation
    implementation(libs.lifecycle.viewmodel.savedstate)
    implementation(libs.navigationevent.compose)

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

// Releases bundle every platform's library from -PprebuiltNativesDir=<dir>/<os>-<arch>/; development builds bundle
// the one built locally by scripts/build_native*.
val localNative = rootProject.file("native/build/${HostPlatform.arch}/${HostPlatform.nativeLibrary("dcomp_host")}")
val nativeFiles: Map<String, File> =
    providers.gradleProperty("prebuiltNativesDir").orNull?.let { dir ->
        listOf(
            "windows-x64/dcomp_host.dll",
            "windows-arm64/dcomp_host.dll",
            "linux-x64/libdcomp_host.so",
            "linux-arm64/libdcomp_host.so",
        ).associateWith { file(dir).resolve(it) }
    } ?: mapOf("${HostPlatform.os}-${HostPlatform.arch}/${localNative.name}" to localNative)

tasks.jar {
    nativeFiles.forEach { (entry, library) ->
        from(library) { into("natives/${entry.substringBefore('/')}") }
    }
}

tasks.withType<AbstractPublishToMaven>().configureEach {
    val libraries = nativeFiles.values
    doFirst {
        val missing = libraries.filterNot { it.isFile }
        check(missing.isEmpty()) { "Refusing to publish without native libraries: $missing" }
    }
}

tasks.test {
    filter { excludeTestsMatching("dev.composedcomp.internal.NativeAbiSmokeTest") }
    // DcompAbiTest compares the FFM bindings with the C header.
    inputs.file(rootProject.file("native/include/dcomp_host.h"))
    // The export check runs only when a built library is given.
    val path = "compose.dcomp.native.path"
    providers.systemProperty(path).orNull?.let {
        val library = rootProject.file(it)
        inputs.file(library)
        systemProperty(path, library.absolutePath)
    }
}

val abi4Native = tasks.register<Sync>("abi4Native") {
    from({ zipTree(abi4Host.singleFile) }) {
        include("natives/${HostPlatform.os}-${HostPlatform.arch}/${localNative.name}")
        eachFile { path = name }
    }
    includeEmptyDirs = false
    into(layout.buildDirectory.dir("abi4-native"))
}

// Separate from :host:test because it needs the native library to be built first.
tasks.register<Test>("nativeSmokeTest") {
    description = "Loads the library bundled in the host jar, and one with an older ABI, without a window."
    group = "verification"
    useJUnitPlatform()
    filter { includeTestsMatching("dev.composedcomp.internal.NativeAbiSmokeTest") }
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val testSources = sourceSets.test.get()
    testClassesDirs = testSources.output.classesDirs
    classpath = (testSources.runtimeClasspath - sourceSets.main.get().output) + files(tasks.jar)
    inputs.files(abi4Native)
    val abi4Library = layout.buildDirectory.file("abi4-native/${localNative.name}")
    doFirst {
        systemProperty("compose.dcomp.smoke.abi4Native", abi4Library.get().asFile.path)
        systemProperty("compose.dcomp.smoke.classpath", classpath.asPath)
    }
}

mavenPublishing {
    pom {
        description = "Zero-AWT native window host for Compose Multiplatform (Skiko) on Windows (Win32 + DirectComposition + D3D12) and Linux Wayland (EGL/GLES3 + subsurfaces)."
    }
}
