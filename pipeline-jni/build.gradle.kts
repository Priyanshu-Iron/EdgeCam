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
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets { named("main") { jniLibs.directories.add("build/jniLibs") } }
}

val pipelineDir = rootProject.file("pipeline")
val androidJniLib = pipelineDir.resolve("build/android-arm64/jni/libedgecam_jni.so")
// macOS only (the brief's host): Linux would need libedgecam_jni.so here.
val hostJniLib = pipelineDir.resolve("build/host/jni/libedgecam_jni.dylib")

// Everything the native libraries are built from; build/ and the Python/test trees are not inputs.
val nativeSources = fileTree(pipelineDir) {
    include("src/**", "include/**", "jni/**", "generators/**", "cmake/**", "**/CMakeLists.txt", "CMakePresets.json")
    exclude("build/**")
}

// The cmake presets need tools/env.sh (cmake on PATH, the NDK, Halide, the JDK). The Gradle daemon keeps the
// environment of the shell that started it, so a daemon started unsourced must be stopped (./gradlew --stop).
fun Task.requireNativeEnv() = doFirst {
    val missing = buildList {
        for (name in listOf("ANDROID_NDK_HOME", "HALIDE_ROOT", "JAVA_HOME")) {
            if (System.getenv(name).isNullOrEmpty()) add(name)
        }
        val path = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        if (path.none { File(it, "cmake").canExecute() }) add("cmake on PATH")
    }
    if (missing.isNotEmpty()) {
        throw GradleException(
            "pipeline-jni: run `source tools/env.sh` first (missing ${missing.joinToString()}); " +
                "if a Gradle daemon was started without it, run ./gradlew --stop",
        )
    }
}

val buildHostJni = tasks.register<Exec>("buildHostJni") {
    description = "Builds the host libedgecam_jni.dylib the JVM unit tests load (needs source tools/env.sh)."
    inputs.files(nativeSources).withPropertyName("nativeSources")
    outputs.file(hostJniLib).withPropertyName("hostJniLib")
    workingDir = pipelineDir
    commandLine("bash", "-c", "cmake --preset host && cmake --build --preset host --target edgecam_jni")
    requireNativeEnv()
}

val buildAndroidJni = tasks.register<Exec>("buildAndroidJni") {
    description = "Builds libedgecam_jni.so for arm64-v8a with pipeline/'s CMake presets (needs source tools/env.sh)."
    inputs.files(nativeSources).withPropertyName("nativeSources")
    outputs.file(androidJniLib).withPropertyName("androidJniLib")
    // Both tasks configure and build the host preset in the same directory: never at the same time.
    mustRunAfter(buildHostJni)
    workingDir = pipelineDir
    commandLine(
        "bash", "-c",
        "cmake --preset host && cmake --build --preset host --target edgecam_generators && " +
            "cmake --preset android-arm64 && cmake --build --preset android-arm64 --target edgecam_jni",
    )
    requireNativeEnv()
}

val copyAndroidJni = tasks.register<Copy>("copyAndroidJni") {
    dependsOn(buildAndroidJni)
    from(androidJniLib)
    into(layout.projectDirectory.dir("build/jniLibs/arm64-v8a"))
}

tasks.named("preBuild") { dependsOn(copyAndroidJni) }

tasks.withType<Test>().configureEach {
    dependsOn(buildHostJni)
    // The library is an input, so a rebuilt .dylib reruns the tests (the property alone is only a string).
    inputs.file(hostJniLib).withPropertyName("hostJniLib").withPathSensitivity(PathSensitivity.NONE)
    systemProperty("edgecam.jniLib", hostJniLib.absolutePath)
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
}
