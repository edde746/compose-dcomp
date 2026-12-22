// Uses the staged dev.edde746:compose-dcomp-* publications the way an application would:
// `./gradlew publishToMavenLocal -Dmaven.repo.local=<repo>`, then
// `./gradlew -p consumer-check run -PdcompRepo=<repo>` inside a graphical session.
pluginManagement {
    includeBuild("../build-logic")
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
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "compose-dcomp-consumer"
