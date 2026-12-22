// Kotlin/Compose module whose runtime classpaths put compose-dcomp-shims ahead of the Compose jars it replaces.
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    jvmToolchain(25)
}

val skikoRuntime = the<VersionCatalogsExtension>().named("libs")
    .findLibrary("skiko-runtime-${HostPlatform.os}-${HostPlatform.arch}").get()

dependencies {
    testImplementation(kotlin("test"))
    testRuntimeOnly(skikoRuntime)
}

fun shimsOf(configuration: Configuration): FileCollection =
    configuration.incoming.artifactView {
        componentFilter {
            (it is ProjectComponentIdentifier && it.projectPath == ":shims") ||
                (it is ModuleComponentIdentifier && it.module == "compose-dcomp-shims")
        }
    }.files

sourceSets {
    main { runtimeClasspath = shimsOf(configurations.runtimeClasspath.get()) + runtimeClasspath }
    test { runtimeClasspath = shimsOf(configurations.testRuntimeClasspath.get()) + runtimeClasspath }
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
