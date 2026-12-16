import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun readConfigProp(primaryKey: String, fallbackKey: String? = null, defaultValue: String = ""): String {
    val raw = localProps.getProperty(primaryKey)
        ?: fallbackKey?.let { localProps.getProperty(it) }
        ?: System.getenv(primaryKey)
        ?: fallbackKey?.let { System.getenv(it) }
        ?: defaultValue
    return raw.trim()
}

fun escapeForBuildConfig(value: String): String {
    return value.replace("\\", "\\\\").replace("\"", "\\\"")
}

fun resolveKeystoreFile(rawPath: String): File? {
    if (rawPath.isBlank()) return null
    val direct = File(rawPath)
    if (direct.isAbsolute) return direct
    val fromRoot = rootProject.file(rawPath)
    if (fromRoot.exists()) return fromRoot
    val fromModule = project.file(rawPath)
    if (fromModule.exists()) return fromModule
    return fromRoot
}

val arcMoveApiBaseUrl = readConfigProp(
    primaryKey = "ARCMOVE_API_BASE_URL",
    defaultValue = "https://arcmove.web.id"
).trimEnd('/')

val arcMoveEd25519PublicKey = readConfigProp(
    primaryKey = "ARCMOVE_ED25519_PUBLIC_KEY",
    fallbackKey = "ARCMOVE_LICENSE_PUBLIC_KEY",
    defaultValue = ""
)

val releaseStoreFilePath = readConfigProp("ARCMOVE_STORE_FILE")
val releaseStorePassword = readConfigProp("ARCMOVE_STORE_PASSWORD")
val releaseKeyAlias = readConfigProp("ARCMOVE_KEY_ALIAS")
val releaseKeyPassword = readConfigProp("ARCMOVE_KEY_PASSWORD")
val resolvedKeystoreFile = resolveKeystoreFile(releaseStoreFilePath)

val hasReleaseSigning = resolvedKeystoreFile != null &&
    resolvedKeystoreFile.exists() &&
    releaseStorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

val hasEd25519PublicKey = arcMoveEd25519PublicKey.isNotEmpty()

android {
    namespace = "com.arcmove.app"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.arcmove.app"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "2.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += "arm64-v8a"
        }

        buildConfigField(
            "String",
            "ARCMOVE_API_BASE_URL",
            "\"${escapeForBuildConfig(arcMoveApiBaseUrl)}\""
        )
        buildConfigField(
            "String",
            "ARCMOVE_ED25519_PUBLIC_KEY",
            "\"${escapeForBuildConfig(arcMoveEd25519PublicKey)}\""
        )
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = resolvedKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// Release safety guards (100% Gradle 9 Configuration-Cache safe; never blocks Debug/CI tasks).
val isReleaseTaskRequested = gradle.startParameter.taskNames.any {
    it.contains("Release", ignoreCase = true)
}
if (isReleaseTaskRequested) {
    if (!hasEd25519PublicKey) {
        throw GradleException(
            "Build Release dibatalkan: ARCMOVE_ED25519_PUBLIC_KEY / ARCMOVE_LICENSE_PUBLIC_KEY " +
                "belum dikonfigurasi di local.properties atau environment variables."
        )
    }
    if (!hasReleaseSigning) {
        throw GradleException(
            "Build Release dibatalkan: konfigurasi signing keystore (ARCMOVE_STORE_FILE, " +
                "ARCMOVE_STORE_PASSWORD, ARCMOVE_KEY_ALIAS, ARCMOVE_KEY_PASSWORD) belum lengkap " +
                "atau file keystore tidak ditemukan."
        )
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.material)
    implementation(libs.onnxruntime.android)
    implementation(libs.mlkit.text.recognition)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
