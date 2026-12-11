// M3 Task 6: Kotlin wrapper over libedgecam_jni (spec 5.2). The native library is built by pipeline/'s CMake presets,
// not by externalNativeBuild: the Android build needs the host-built Halide generators first (preset android-arm64
// reads them from pipeline/build/host). JVM unit tests load the host .dylib through the edgecam.jniLib property.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.edgecam.pipelinejni"
    compileSdk = 36

    defaultConfig {
        minSdk = 33
        ndk { abiFilters += "arm64-v8a" }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets { named("main") { jniLibs.directories.add("build/jniLibs") } }
}

val pipelineDir = rootProject.file("pipeline")

val buildAndroidJni = tasks.register<Exec>("buildAndroidJni") {
    description = "Builds libedgecam_jni.so for arm64-v8a with pipeline/'s CMake presets (needs source tools/env.sh)."
    workingDir = pipelineDir
    commandLine(
        "bash", "-c",
        "cmake --preset host && cmake --build --preset host --target edgecam_generators && " +
            "cmake --preset android-arm64 && cmake --build --preset android-arm64 --target edgecam_jni",
    )
}

val copyAndroidJni = tasks.register<Copy>("copyAndroidJni") {
    dependsOn(buildAndroidJni)
    from(pipelineDir.resolve("build/android-arm64/jni/libedgecam_jni.so"))
    into(layout.projectDirectory.dir("build/jniLibs/arm64-v8a"))
}

tasks.named("preBuild") { dependsOn(copyAndroidJni) }

val buildHostJni = tasks.register<Exec>("buildHostJni") {
    description = "Builds the host libedgecam_jni.dylib the JVM unit tests load (needs source tools/env.sh)."
    workingDir = pipelineDir
    commandLine("bash", "-c", "cmake --preset host && cmake --build --preset host --target edgecam_jni")
}

val hostJniLib: String = pipelineDir.resolve("build/host/jni/libedgecam_jni.dylib").absolutePath

tasks.withType<Test>().configureEach {
    dependsOn(buildHostJni)
    systemProperty("edgecam.jniLib", hostJniLib)
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
}
