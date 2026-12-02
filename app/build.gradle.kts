import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.replock.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sonukrmurmu.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"
    }

    // Release signing — always the SAME existing key (never generate a new one), so every
    // `./gradlew assembleRelease` can be installed in place with `adb install -r`.
    // Passwords are never stored in the project. They come from either:
    //   - env vars REPLOCK_STORE_PASSWORD / REPLOCK_KEY_PASSWORD (push-update.sh asks for them), or
    //   - RepLock/keystore.properties (storeFile, storePassword, keyAlias, keyPassword; git-ignored).
    val keystoreProps = Properties().apply {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    val releaseStoreFile = keystoreProps.getProperty("storeFile")
        ?: System.getenv("REPLOCK_STORE_FILE")
        ?: "${System.getProperty("user.home")}/DaVinci Resolve Media/replock-release.jks"
    val releaseStorePassword = keystoreProps.getProperty("storePassword") ?: System.getenv("REPLOCK_STORE_PASSWORD")
    val releaseKeyAlias = keystoreProps.getProperty("keyAlias") ?: System.getenv("REPLOCK_KEY_ALIAS") ?: "sonu"
    val releaseKeyPassword = keystoreProps.getProperty("keyPassword")
        ?: System.getenv("REPLOCK_KEY_PASSWORD")
        ?: releaseStorePassword
    if (releaseStorePassword != null && file(releaseStoreFile).exists()) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // Keep .so files uncompressed + 16 KB page-aligned (Android 15/16 requirement)
            useLegacyPackaging = false
        }
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    // Core Android
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    // Compose + Material 3
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // DataStore Preferences
    implementation(libs.androidx.datastore.preferences)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Phase 3: CameraX + MediaPipe Pose Landmarker
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mediapipe.tasks.vision)

    // Debug tooling
    debugImplementation(libs.androidx.ui.tooling)
}
