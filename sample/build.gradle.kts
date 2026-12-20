import java.util.Locale

plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    application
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
    shimsOnly(project(":shims"))
    runtimeOnly(skikoRuntimeArtifact)
}

application {
    mainClass.set("dev.composedcomp.sample.SampleAppKt")
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
    )
}

tasks.withType<JavaExec>().configureEach {
    // Ensure :shims classes always precede ui-desktop / foundation-desktop on the runtime classpath
    inputs.files(shimsOnly)
    doFirst {
        val shimsFiles = shimsOnly.files
        val shimsPaths = shimsFiles.map { it.absolutePath }.toSet()
        val rest = classpath.files.filter { it.absolutePath !in shimsPaths }
        classpath = files(shimsFiles) + files(rest)
    }
}

tasks.named<CreateStartScripts>("startScripts") {
    inputs.files(shimsOnly)
    doFirst {
        val shimsFiles = shimsOnly.files
        val shimsPaths = shimsFiles.map { it.absolutePath }.toSet()
        val current = classpath?.files ?: emptySet()
        val rest = current.filter { it.absolutePath !in shimsPaths }
        classpath = files(shimsFiles) + files(rest)
    }
}

tasks.withType<Tar>().configureEach {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.withType<Zip>().configureEach {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.named<Sync>("installDist") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.register("runSample") {
    group = "application"
    description = "Alias for :sample:run to launch the DirectComposition sample app."
    dependsOn(tasks.named("run"))
}
