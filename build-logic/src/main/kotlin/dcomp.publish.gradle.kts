// Publishes a module as dev.edde746:compose-dcomp-<module>:<composeDcomp.version>.
// `./gradlew publishToMavenLocal` installs it in the local Maven repository;
// `./gradlew publishAllPublicationsToMavenRepository -PmavenRepo=<folder> -PprebuiltNativesDir=<folder>`
// stages it for upload, signed when ORG_GRADLE_PROJECT_signingInMemoryKey is set.
import com.vanniktech.maven.publish.JavadocJar

plugins {
    id("com.vanniktech.maven.publish")
}

val artifactName = "compose-dcomp-${project.name}"

group = "dev.edde746"
version = providers.gradleProperty("composeDcomp.version").get()

mavenPublishing {
    coordinates(group.toString(), artifactName, version.toString())
    configureBasedOnAppliedPlugins(javadocJar = JavadocJar.None())
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
    pom {
        name = artifactName
        url = "https://github.com/edde746/compose-dcomp"
        inceptionYear = "2026"
        licenses {
            license {
                name = "Apache-2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                distribution = "repo"
            }
        }
        developers {
            developer {
                id = "edde746"
                name = "edde746"
                url = "https://github.com/edde746"
            }
        }
        scm {
            url = "https://github.com/edde746/compose-dcomp"
            connection = "scm:git:https://github.com/edde746/compose-dcomp.git"
            developerConnection = "scm:git:ssh://git@github.com/edde746/compose-dcomp.git"
        }
    }
}

providers.gradleProperty("mavenRepo").orNull?.let { mavenRepo ->
    publishing {
        repositories {
            maven {
                name = "maven"
                url = uri(mavenRepo)
            }
        }
    }
}

val licence = rootProject.layout.projectDirectory.file("LICENSE")
tasks.withType<AbstractArchiveTask>().configureEach {
    from(licence) { into("META-INF/licenses/$artifactName") }
}
