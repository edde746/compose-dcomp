import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.tasks.bundling.AbstractArchiveTask

plugins {
    kotlin("jvm") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
}

// Libraries publish as dev.edde746:compose-dcomp-<module>:<composeDcomp.version>.
// `./gradlew publishToMavenLocal` installs them in the local Maven repository;
// `./gradlew publishAllPublicationsToMavenRepository -PmavenRepo=<folder> -PprebuiltNativesDir=<folder>`
// stages them for upload to Cloudflare R2 (served at https://maven.edde746.dev/),
// signed when ORG_GRADLE_PROJECT_signingInMemoryKey / ..._signingInMemoryKeyPassword are set.
val licenceFiles = files("LICENSE")

subprojects {
    group = "dev.edde746"
    version = providers.gradleProperty("composeDcomp.version").get()

    val artifactIdName = "compose-dcomp-${project.name}"
    val licences = "META-INF/licenses/$artifactIdName"

    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            coordinates(group.toString(), artifactIdName, version.toString())
            configureBasedOnAppliedPlugins(javadocJar = JavadocJar.None())
            if (providers.gradleProperty("signingInMemoryKey").isPresent) {
                signAllPublications()
            }
            pom {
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
            extensions.configure<PublishingExtension> {
                repositories {
                    maven {
                        name = "maven"
                        url = uri(mavenRepo)
                    }
                }
            }
        }
        tasks.withType<AbstractArchiveTask>().configureEach {
            from(licenceFiles) { into(licences) }
        }
    }
}
