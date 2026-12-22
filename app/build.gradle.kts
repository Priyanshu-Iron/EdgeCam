import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

fun properties(file: File) = Properties().apply { file.inputStream().use(::load) }

val version = properties(rootProject.file("version.properties"))

/** Where the release key comes from (docs/superpowers/specs/2026-12-11-m8-release-design.md, D3 and D4). */
sealed interface Signing {
    class Release(val source: String, val store: File, val storePassword: String, val alias: String, val keyPassword: String) : Signing
    class DebugFallback(val reason: String) : Signing
    class Invalid(val reason: String) : Signing
}

/** Environment first, then keystore.properties, else the debug key. A partial configuration is an error, never a fallback. */
fun resolveSigning(): Signing {
    fun release(source: String, store: File, storePassword: String, alias: String, keyPassword: String) =
        if (store.isFile) Signing.Release(source, store, storePassword, alias, keyPassword)
        else Signing.Invalid("storeFile not found: $store")

    val names = listOf("EDGECAM_KEYSTORE", "EDGECAM_KEYSTORE_PASSWORD", "EDGECAM_KEY_ALIAS")
    val env = names.map { providers.environmentVariable(it).orNull.orEmpty() }
    if (env.any { it.isNotEmpty() }) {
        val missing = names.filterIndexed { i, _ -> env[i].isEmpty() }
        if (missing.isNotEmpty()) return Signing.Invalid("incomplete environment configuration, missing ${missing.joinToString()}")
        return release("env", rootProject.file(env[0]), env[1], env[2], env[1])
    }
    val file = rootProject.file(providers.gradleProperty("edgecam.keystoreProperties").getOrElse("keystore.properties"))
    if (!file.isFile) return Signing.DebugFallback("no keystore configured")
    val p = properties(file)
    val keys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
    val missing = keys.filter { p.getProperty(it).isNullOrBlank() }
    if (missing.isNotEmpty()) return Signing.Invalid("${file.name} has no value for ${missing.joinToString()}")
    val (store, storePassword, alias, keyPassword) = keys.map(p::getProperty)
    return release("file", rootProject.file(store), storePassword, alias, keyPassword)
}

val signing = resolveSigning()

android {
    namespace = "com.edgecam.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.edgecam.app"
        minSdk = 33
        targetSdk = 36
        versionCode = version.getProperty("VERSION_CODE").toInt()
        versionName = version.getProperty("VERSION_NAME")
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sourceSets["main"].assets.srcDir("../pipeline/params/tuned")

    signingConfigs {
        (signing as? Signing.Release)?.let { key ->
            create("release") {
                storeFile = key.store
                storePassword = key.storePassword
                keyAlias = key.alias
                keyPassword = key.keyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            vcsInfo.include = false
        }
    }

    // An opaque signed blob that changes with the toolchain.
    dependenciesInfo { includeInApk = false }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":camera"))
    implementation(project(":processing"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.kotlin.test)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}

tasks.register("signingStatus") {
    description = "Prints which key signs the release APK. Passwords are never printed."
    val line = when (val s = signing) {
        is Signing.Release -> "SIGNING=release source=${s.source} alias=${s.alias}"
        is Signing.DebugFallback -> "SIGNING=debug-fallback reason=${s.reason}"
        is Signing.Invalid -> "SIGNING=error reason=${s.reason}"
    }
    doLast {
        if (line.startsWith("SIGNING=error")) throw GradleException(line)
        println(line)
    }
}

val versionName: String = version.getProperty("VERSION_NAME")

val copyDist = tasks.register("copyDist") {
    description = "Copies the release APK, its R8 mapping and checksums to dist/."
    val apks = layout.buildDirectory.dir("outputs/apk/release")
    val mapping = layout.buildDirectory.file("outputs/mapping/release/mapping.txt")
    val dist = rootProject.layout.projectDirectory.dir("dist").asFile
    val debugSigned = signing is Signing.DebugFallback
    val name = "edgecam-$versionName-${if (debugSigned) "debugsigned" else "release"}.apk"
    doLast {
        val apk = apks.get().asFile.listFiles().orEmpty().single { it.extension == "apk" }
        dist.mkdirs()
        val outputs = listOf(apk.copyTo(File(dist, name), true), mapping.get().asFile.copyTo(File(dist, "mapping.txt"), true))
        File(dist, "SHA256SUMS").writeText(outputs.joinToString("") { f ->
            val digest = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
            digest.joinToString("") { b -> "%02x".format(b) } + "  ${f.name}\n"
        })
        println("Wrote dist/$name")
        if (debugSigned) println("""
            ==============================================================
             EdgeCam: NO RELEASE KEY CONFIGURED. This APK is DEBUG-SIGNED.
             It is fine for testing on your phone. Do not publish it.
             Create a key with tools/make-keystore.sh (see README).
            ==============================================================
        """.trimIndent())
    }
}

tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    val invalid = (signing as? Signing.Invalid)?.reason
    doFirst { if (invalid != null) throw GradleException("SIGNING=error reason=$invalid") }
}
tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(copyDist) }
