plugins {
    id("dcomp.app")
}

dependencies {
    implementation(project(":host"))
    implementation(project(":testkit"))
}

tasks.register<JavaExec>("run") {
    group = "application"
    description = "Launches the interactive sample with the libraries built by scripts/build_native*."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "dev.composedcomp.sample.SampleAppKt"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val nativeDir = rootProject.file("native/build/${HostPlatform.arch}")
    systemProperty("compose.dcomp.native.path", nativeDir.resolve(HostPlatform.nativeLibrary("dcomp_host")).path)
    systemProperty("compose.dcomp.testkit.path", nativeDir.resolve(HostPlatform.nativeLibrary("dcomp_testkit")).path)
}
