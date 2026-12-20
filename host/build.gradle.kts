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

val hostArchTag: String = run {
    val arch = System.getProperty("os.arch", "amd64").lowercase(Locale.ROOT)
    if (arch.contains("aarch64") || arch.contains("arm64")) "windows-arm64" else "windows-x64"
}

val skikoRuntimeArtifact: String =
    if (hostArchTag == "windows-arm64") {
        "org.jetbrains.skiko:skiko-awt-runtime-windows-arm64:0.156.1"
    } else {
        "org.jetbrains.skiko:skiko-awt-runtime-windows-x64:0.156.1"
    }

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

// Bundle compiled dcomp_host.dll into JAR resources when built locally (arch-aware)
val nativeDllFile = rootProject.layout.projectDirectory.file("native/build/dcomp_host.dll")
tasks.named<Jar>("jar") {
    if (nativeDllFile.asFile.isFile) {
        from(nativeDllFile) {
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
