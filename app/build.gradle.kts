import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * Optional local overrides, e.g. a LAN address for the local Rust backend
 * (production default is the Cloudflare Worker, see cloudflare/README.md):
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
        versionCode = 4
        versionName = "0.3.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Default endpoint: production Cloudflare Worker (always on, no laptop needed).
        // Override via local.properties for local dev, e.g. ws://<pc-lan-ip>:9001/ws
        // for the Rust backend on the same Wi-Fi, or ws://10.0.2.2:9001/ws on an emulator.
        buildConfigField(
            "String",
            "DEFAULT_SERVER_URL",
            "\"${localProp("arbattle.serverUrl", "wss://ar-battle-server.adamalk4.workers.dev/ws")}\""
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