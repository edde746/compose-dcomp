plugins {
    id("dcomp.module")
    id("dcomp.publish")
}

// The consumer supplies Compose through compose-dcomp-host, which pins the versions these classes replace.
configurations.testImplementation { extendsFrom(configurations.compileOnly.get()) }

dependencies {
    compileOnly(libs.compose.runtime)
    compileOnly(libs.compose.ui)
    compileOnly(libs.compose.ui.text)
    compileOnly(libs.compose.foundation)
    compileOnly(libs.skiko.awt)
    compileOnly(libs.coroutines.core)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        optIn.addAll(
            "androidx.compose.ui.InternalComposeUiApi",
            "androidx.compose.ui.ExperimentalComposeUiApi",
        )
    }
    // The replaced classes implement and call internal declarations of these modules.
    friendPaths.from(
        configurations.compileClasspath.map { classpath ->
            classpath.files.filter {
                it.name.startsWith("foundation-desktop-") || it.name.startsWith("ui-text-desktop-")
            }
        }
    )
}

mavenPublishing {
    pom {
        description = "Zero-AWT classpath shims for Compose Multiplatform desktop hosting on Windows and Linux Wayland."
    }
}
