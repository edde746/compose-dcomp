pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        // :host:nativeSmokeTest loads the native library of a released host jar as an older ABI.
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
include(":testkit")
include(":sample")
include(":harness")
