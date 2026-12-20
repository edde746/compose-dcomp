plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.vanniktech.maven.publish")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    compileOnly("org.jetbrains.compose.runtime:runtime-desktop:1.13.0")
    compileOnly("org.jetbrains.compose.ui:ui-desktop:1.13.0")
    compileOnly("org.jetbrains.compose.ui:ui-text-desktop:1.13.0")
    compileOnly("org.jetbrains.compose.foundation:foundation-desktop:1.13.0")
    compileOnly("org.jetbrains.skiko:skiko-awt:0.156.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.compose.runtime:runtime-desktop:1.13.0")
    testImplementation("org.jetbrains.compose.ui:ui-desktop:1.13.0")
    testImplementation("org.jetbrains.compose.ui:ui-text-desktop:1.13.0")
    testImplementation("org.jetbrains.compose.foundation:foundation-desktop:1.13.0")
    testImplementation("org.jetbrains.skiko:skiko-awt:0.156.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        optIn.addAll(
            "androidx.compose.ui.InternalComposeUiApi",
            "androidx.compose.ui.ExperimentalComposeUiApi",
        )
    }
    friendPaths.from(
        configurations.compileClasspath.map { cfg ->
            cfg.files.filter {
                it.name.startsWith("foundation-desktop-") || it.name.startsWith("ui-text-desktop-")
            }
        }
    )
}

tasks.test {
    useJUnitPlatform()
    // Ensure compiled shim classes precede upstream JARs during shim unit tests
    val mainClasses = sourceSets["main"].output
    classpath = mainClasses + classpath.minus(mainClasses)
}

mavenPublishing {
    pom {
        name = "compose-dcomp-shims"
        description = "Zero-AWT classpath shims for Compose Multiplatform desktop hosting on Windows and Linux Wayland."
    }
}
