import java.util.Locale

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
}

val dcompVersion = extra["dcompVersion"] as String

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
    shimsOnly("dev.edde746:compose-dcomp-shims:$dcompVersion")
    implementation("dev.edde746:compose-dcomp-shims:$dcompVersion")
    implementation("dev.edde746:compose-dcomp-host:$dcompVersion")
    runtimeOnly(skikoRuntimeArtifact)
}

val runConsumer = tasks.register<JavaExec>("runConsumer") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("consumer.MainKt")
    jvmArgs(
        "--enable-native-access=ALL-UNNAMED",
        "--limit-modules", "java.base,java.logging,jdk.unsupported",
    )
    if (providers.gradleProperty("expectAllNatives").orNull == "true") {
        args("--expect-all-natives")
    }
    inputs.files(shimsOnly)
    doFirst {
        val shimsFiles = shimsOnly.files
        val shimsPaths = shimsFiles.map { it.absolutePath }.toSet()
        val rest = classpath.files.filter { it.absolutePath !in shimsPaths }
        classpath = files(shimsFiles) + files(rest)
    }
}

tasks.named("build") { dependsOn(runConsumer) }
