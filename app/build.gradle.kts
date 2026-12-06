import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing. Locally: keystore.properties next to settings.gradle.kts with storeFile /
// storePassword / keyAlias / keyPassword (created by tools/setup-release-signing.ps1, never
// committed). On GitHub Actions: the IKEY_KEYSTORE_FILE / IKEY_KEYSTORE_PASSWORD / IKEY_KEY_ALIAS /
// IKEY_KEY_PASSWORD environment variables. Without either, release builds are unsigned.
// Every published version MUST be signed with the same key, otherwise phones refuse the update.
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun signingValue(property: String, env: String): String? =
    keystoreProps.getProperty(property)?.takeIf { it.isNotBlank() } ?: System.getenv(env)?.takeIf { it.isNotBlank() }
val releaseStoreFile = signingValue("storeFile", "IKEY_KEYSTORE_FILE")
val hasReleaseKeystore = releaseStoreFile != null

android {
    namespace = "com.ikeyai.keyboard"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ikeyai.keyboard"
        minSdk = 26
        targetSdk = 35
        versionCode = 15
        versionName = "2.8.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // ML Kit's native translator is ~7-8 MB per ABI. 32-bit x86 emulators are not supported.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        // Repository whose GitHub releases are checked; the update card downloads, verifies and
        // installs the release APK in-app.
        // Point this at your own fork, or set it to "" to hide the update check entirely.
        buildConfigField("String", "UPDATE_REPO", "\"msamikayaa/ikey-ai-android\"")
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile!!)
                storePassword = signingValue("storePassword", "IKEY_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "IKEY_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "IKEY_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseKeystore) signingConfig = signingConfigs.getByName("release")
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
        checkReleaseBuilds = true
        abortOnError = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.customview:customview:1.1.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")

    // Networking for Gemini & Groq REST APIs
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // On-device Offline Translation (TR <-> EN)
    implementation("com.google.mlkit:translate:17.0.3")

    // Unit testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    // Real org.json (android.jar's is a stub in JVM tests) and a local HTTP server for the APK downloader.
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
