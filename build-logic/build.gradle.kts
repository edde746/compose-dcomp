plugins {
    `kotlin-dsl`
}

dependencies {
    implementation(libs.plugin.kotlin)
    implementation(libs.plugin.compose.compiler)
    implementation(libs.plugin.maven.publish)
}
