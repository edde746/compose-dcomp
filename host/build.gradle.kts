plugins {
    id("dcomp.module")
    id("dcomp.publish")
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":shims"))
    api(libs.compose.runtime)
    api(libs.compose.ui)
    api(libs.compose.foundation)
    api(libs.coroutines.core)
    // OS-independent on purpose: consumers add skiko-awt-runtime-<os>-<arch> for their platforms.
    api(libs.skiko.awt)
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

mavenPublishing {
    pom {
        description = "Zero-AWT native window host for Compose Multiplatform (Skiko) on Windows (Win32 + DirectComposition + D3D12) and Linux Wayland (EGL/GLES3 + subsurfaces)."
    }
}
