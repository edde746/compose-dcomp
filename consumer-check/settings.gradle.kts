// Consumer verification project for staged dev.edde746:compose-dcomp-* publications.
// Filled via `./gradlew publishToMavenLocal -Dmaven.repo.local=<repo>` and verified via
// `./gradlew -p consumer-check build -PdcompRepo=<repo>`.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri(providers.gradleProperty("dcompRepo").get()) } }
            filter { includeGroup("dev.edde746") }
        }
        google()
        mavenCentral()
    }
}

val dcompVersion: String = java.util.Properties()
    .apply { file("../gradle.properties").inputStream().use { load(it) } }
    .getProperty("composeDcomp.version")
gradle.beforeProject { extensions.extraProperties["dcompVersion"] = dcompVersion }

rootProject.name = "compose-dcomp-consumer"
