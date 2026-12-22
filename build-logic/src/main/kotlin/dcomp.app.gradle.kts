// Runnable module: adds the Skiko native runtime of the build machine.
plugins {
    id("dcomp.module")
}

val skikoRuntime = the<VersionCatalogsExtension>().named("libs")
    .findLibrary("skiko-runtime-${HostPlatform.os}-${HostPlatform.arch}").get()

dependencies {
    runtimeOnly(skikoRuntime)
}
