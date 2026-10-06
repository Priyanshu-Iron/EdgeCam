// Plugin versions live in gradle/libs.versions.toml. The Kotlin JVM plugin is on the
// root classpath so every module (including AGP built-in Kotlin) uses the same Kotlin version.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
