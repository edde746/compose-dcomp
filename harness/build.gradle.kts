plugins {
    id("dcomp.app")
}

dependencies {
    implementation(project(":host"))
    implementation(project(":testkit"))
    implementation(project(":sample"))
}

// scripts/run_harness* start the harness outside Gradle, in the session that owns the display.
tasks.register("writeClasspath") {
    val classpath = sourceSets.main.get().runtimeClasspath
    val output = layout.buildDirectory.file("harness.classpath")
    inputs.files(classpath)
    outputs.file(output)
    doLast { output.get().asFile.writeText(classpath.asPath) }
}
