import java.io.File
import java.util.Locale

plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    jvmToolchain(25)
}

val skikoRuntimeArtifact: String = run {
    val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
    val osTag = if (os.contains("linux")) "linux" else "windows"
    val arch = System.getProperty("os.arch", "amd64").lowercase(Locale.ROOT)
    val cpuTag = if (arch.contains("aarch64") || arch.contains("arm64")) "arm64" else "x64"
    "org.jetbrains.skiko:skiko-awt-runtime-$osTag-$cpuTag:0.156.1"
}

val shimsOnly = configurations.create("shimsOnly") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    implementation(project(":host"))
    implementation(project(":sample"))
    shimsOnly(project(":shims"))
    runtimeOnly(skikoRuntimeArtifact)
}

fun JavaExec.configureShimsFirstClasspath() {
    inputs.files(shimsOnly)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    doFirst {
        val shimsFiles = shimsOnly.files
        val shimsPaths = shimsFiles.map { it.absolutePath }.toSet()
        val rest = classpath.files.filter { it.absolutePath !in shimsPaths }
        classpath = files(shimsFiles) + files(rest)
    }
}

val harnessClasspathOutput = layout.buildDirectory.file("harness.classpath")
val mainRuntimeClasspath = sourceSets["main"].runtimeClasspath

tasks.register("writeClasspath") {
    inputs.files(shimsOnly, mainRuntimeClasspath)
    outputs.file(harnessClasspathOutput)
    doLast {
        val shimsFiles = shimsOnly.files
        val shimsPaths = shimsFiles.map { it.absolutePath }.toSet()
        val cpFiles = mainRuntimeClasspath.files
        val ordered = shimsFiles.toList() + cpFiles.filter { it.absolutePath !in shimsPaths }
        val outFile = harnessClasspathOutput.get().asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(ordered.joinToString(File.pathSeparator) { it.absolutePath })
    }
}

tasks.register<JavaExec>("runHarness") {
    classpath = mainRuntimeClasspath
    mainClass.set("dev.composedcomp.harness.HarnessMainKt")
    configureShimsFirstClasspath()
    val suite = project.findProperty("suite")?.toString() ?: "m1"
    args(suite)
}
