// M3 Task 12: job runner, Ultra HDR writer, MediaStore saving and the foreground ProcessingService (spec 4, 6.7, 7).
// processing -> pipeline-jni, core; both are api dependencies so the app sees PipelineResult and the job types.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.edgecam.processing"
    compileSdk = 36

    defaultConfig {
        minSdk = 33
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":pipeline-jni"))
    api(project(":core"))
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.kotlin.test)
}
