import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * Optional local overrides, e.g. a LAN address for the Rust backend:
 *
 *   # local.properties
 *   arbattle.serverUrl=ws://192.168.1.20:9001/ws
 *
 * See docs/CONFIGURATION.md.
 */
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun localProp(key: String, fallback: String): String =
    (localProps.getProperty(key) ?: fallback).trim()

android {
    namespace = "com.arbattle.game"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.arbattle.game"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Default endpoint. On an emulator 10.0.2.2 maps to the host machine's localhost.
        // For physical device on same LAN, use PC's LAN IP (e.g., 192.168.100.14).
        buildConfigField(
            "String",
            "DEFAULT_SERVER_URL",
            "\"${localProp("arbattle.serverUrl", "ws://192.168.100.14:9001/ws")}\""
        )
        // Pose broadcast rate (Hz) and AR session tuning knobs live in code (AppConfig);
        // this flag keeps the build reproducible for devices without ARCore.
        buildConfigField("boolean", "ARCORE_REQUIRED", "false")
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Signed with the debug key so `assembleRelease` produces an installable APK
            // out of the box. Replace with a real keystore before any public release.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        // Lint findings are reported but must not break an APK build on a fresh clone.
        abortOnError = false
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "kotlin/**",
                "META-INF/*.version"
            )
        }
    }
}

dependencies {
    // Camera preview (fallback / camera-first mode)
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")

    // ARCore. Not bundled as required: the app degrades to a camera-only mode
    // on devices without Google Play Services for AR (see ArAvailability).
    implementation("com.google.ar:core:1.46.0")

    // Multiplayer transport
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Coroutines / lifecycle
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("com.google.android.material:material:1.12.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}