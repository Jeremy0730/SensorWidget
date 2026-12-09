import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Signing: CI passes the keystore through environment variables (see .github/workflows/android.yml);
// local builds read keystore.properties (gitignored). Without either, release builds are unsigned.
val keystoreProps = Properties().apply {
    val env = System.getenv("ANDROID_KEYSTORE_FILE")
    if (!env.isNullOrBlank()) {
        setProperty("storeFile", env)
        setProperty("storePassword", System.getenv("ANDROID_KEYSTORE_PASSWORD"))
        setProperty("keyAlias", System.getenv("ANDROID_KEY_ALIAS"))
        setProperty("keyPassword", System.getenv("ANDROID_KEY_PASSWORD"))
    } else {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
}

// CI overrides these with -PversionCode / -PversionName; local builds use the defaults.
val appVersionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1000
val appVersionName = (findProperty("versionName") as String?) ?: "1.0"

android {
    namespace = "com.lonny.sensorwidget"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.lonny.sensorwidget"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        // Phones are ARM; skipping x86 builds of MapLibre's native library halves the APK.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    signingConfigs {
        if (keystoreProps.isNotEmpty()) create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile")) // absolute paths are kept as-is
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.maplibre.gl:android-sdk:13.8.0")
    implementation("androidx.car.app:app:1.7.0")
    testImplementation("junit:junit:4.13.2")
}
