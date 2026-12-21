pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        // Released compose-dcomp-host jars: :host:nativeSmokeTest loads 0.3.0's native library as an older ABI.
        exclusiveContent {
            forRepository { maven("https://maven.edde746.dev") }
            filter { includeModule("dev.edde746", "compose-dcomp-host") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "compose-dcomp"

include(":shims")
include(":host")
include(":sample")
include(":harness")
