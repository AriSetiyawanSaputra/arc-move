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

fun readLocalProp(primaryKey: String, fallbackKey: String? = null, defaultValue: String = ""): String {
    val raw = localProps.getProperty(primaryKey)
        ?: fallbackKey?.let { localProps.getProperty(it) }
        ?: defaultValue
    return raw.trim()
}

fun escapeForBuildConfig(value: String): String {
    return value.replace("\\", "\\\\").replace("\"", "\\\"")
}

val arcMoveApiBaseUrl = readLocalProp(
    primaryKey = "ARCMOVE_API_BASE_URL",
    defaultValue = "https://arcmove.web.id"
).trimEnd('/')

val arcMoveEd25519PublicKey = readLocalProp(
    primaryKey = "ARCMOVE_ED25519_PUBLIC_KEY",
    fallbackKey = "ARCMOVE_LICENSE_PUBLIC_KEY",
    defaultValue = ""
)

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
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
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
