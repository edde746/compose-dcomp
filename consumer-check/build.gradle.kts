import java.util.Properties

plugins {
    id("dcomp.app")
    application
}

val dcompVersion = Properties()
    .apply { file("../gradle.properties").inputStream().use { load(it) } }
    .getProperty("composeDcomp.version")

dependencies {
    implementation("dev.edde746:compose-dcomp-host:$dcompVersion")
}

application {
    mainClass = "consumer.MainKt"
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        "--limit-modules", "java.base,java.logging,jdk.unsupported",
    )
}
