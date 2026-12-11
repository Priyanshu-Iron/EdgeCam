plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.withType<Test>().configureEach {
    systemProperty("edgecam.testdata", rootProject.file("testdata").absolutePath)
    // Cross-reader check: pass the stores through and make the task rerun when they change.
    for (name in listOf("EDGECAM_SCHEMA2_STORE", "EDGECAM_STORE")) {
        val v = providers.environmentVariable(name).orNull
        if (v != null) environment(name, v)
        inputs.property("env.$name", v ?: "")
    }
}
