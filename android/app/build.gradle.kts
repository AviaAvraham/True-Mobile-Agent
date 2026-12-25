import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Optional build-time secrets. Values come from the gitignored
// android/secrets.properties or the environment; defaults match
// `model/Secrets.kt`. Never commit secrets.properties.
val secretsProps = Properties()
val secretsFile = rootProject.file("secrets.properties")
if (secretsFile.exists()) {
    FileInputStream(secretsFile).use { secretsProps.load(it) }
}

fun secretValue(name: String, fallback: String): String {
    val fromFile = secretsProps.getProperty(name)
    if (!fromFile.isNullOrEmpty()) return fromFile
    val fromEnv = System.getenv(name)
    if (!fromEnv.isNullOrEmpty()) return fromEnv
    return fallback
}

fun kotlinString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val secretApiKey = secretValue("MOBILEAGENT_API_KEY", "")
val secretBaseUrl = secretValue("MOBILEAGENT_BASE_URL", "")
val secretModel = secretValue("MOBILEAGENT_MODEL", "")
val secretModelSeesImages = secretValue("MOBILEAGENT_MODEL_SEES_IMAGES", "true")
    .trim().lowercase() !in setOf("false", "0", "no")
val secretMaxTokens = secretValue("MOBILEAGENT_MAX_TOKENS", "0").trim().toIntOrNull() ?: 0
val secretFallbackModels = secretValue("MOBILEAGENT_FALLBACK_MODELS", "")

android {
    namespace = "com.mobileagent"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mobileagent"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "2.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "MOBILEAGENT_API_KEY", kotlinString(secretApiKey))
        buildConfigField("String", "MOBILEAGENT_BASE_URL", kotlinString(secretBaseUrl))
        buildConfigField("String", "MOBILEAGENT_MODEL", kotlinString(secretModel))
        buildConfigField("boolean", "MOBILEAGENT_MODEL_SEES_IMAGES", secretModelSeesImages.toString())
        buildConfigField("int", "MOBILEAGENT_MAX_TOKENS", secretMaxTokens.toString())
        buildConfigField("String", "MOBILEAGENT_FALLBACK_MODELS", kotlinString(secretFallbackModels))
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        release {
            // Signed with the debug key so `assembleRelease` works out of the
            // box. Replace with a real signing config before publishing.
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    lint {
        abortOnError = false
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    sourceSets {
        getByName("test") {
            kotlin.srcDir("src/sharedTest/kotlin")
        }
        getByName("androidTest") {
            kotlin.srcDir("src/sharedTest/kotlin")
        }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.datastore.preferences)
    implementation(libs.okhttp)
    implementation(libs.browser)

    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.robolectric)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.compose.ui.test.junit4)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.core.ktx)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.compose.ui.test.junit4)
}
