plugins {
    alias(libs.plugins.android.application) apply false
    // AGP 9 has built-in Kotlin support; declaring KGP here only pins the Kotlin version.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

// Optional: keep build outputs outside synced folders (OneDrive/Dropbox lock files mid-build).
// Set starfollower.buildRoot in ~/.gradle/gradle.properties to enable.
providers.gradleProperty("starfollower.buildRoot").orNull?.let { root ->
    allprojects { layout.buildDirectory.set(file("$root/${project.name}")) }
}