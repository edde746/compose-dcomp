import org.gradle.jvm.tasks.Jar
import java.util.Locale

plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    `maven-publish`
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

dependencies {
    // Shims MUST come before ui-desktop and foundation-desktop on the runtime classpath.
    api(project(":shims"))
    shimsOnly(project(":shims"))
    api("org.jetbrains.compose.runtime:runtime-desktop:1.13.0")
    api("org.jetbrains.compose.ui:ui-desktop:1.13.0")
    api("org.jetbrains.compose.foundation:foundation-desktop:1.13.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation(skikoRuntimeArtifact)

    testImplementation(kotlin("test"))
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        optIn.addAll(
            "androidx.compose.ui.InternalComposeUiApi",
            "androidx.compose.ui.ExperimentalComposeUiApi",
        )
    }
}

// Bundle compiled native host library (dcomp_host.dll on Windows, libdcomp_host.so on Linux) into JAR resources
val nativeLibFileName = if (hostOsTag == "windows") "dcomp_host.dll" else "libdcomp_host.so"
val nativeLibFile = rootProject.layout.projectDirectory.file("native/build/$nativeLibFileName")
tasks.named<Jar>("jar") {
    if (nativeLibFile.asFile.isFile) {
        from(nativeLibFile) {
            into("natives/$hostArchTag")
        }
    }
}

tasks.test {
    useJUnitPlatform()
    inputs.files(shimsOnly)
    doFirst {
        val shimsFiles = shimsOnly.files
        val shimsPaths = shimsFiles.map { it.absolutePath }.toSet()
        val rest = classpath.files.filter { it.absolutePath !in shimsPaths }
        classpath = files(shimsFiles) + files(rest)
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "compose-dcomp-host"
        }
    }
}
