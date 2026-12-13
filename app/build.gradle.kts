import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// APKs default to arm64 (nearly every phone in use). Pass -Pabis=x86_64 (or a comma list) for
// the emulator. An app bundle for Google Play carries all three; Play sends each phone only its own.
val isBundle = gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }
val targetAbis = (findProperty("abis") as String? ?: if (isBundle) "arm64-v8a,armeabi-v7a,x86_64" else "arm64-v8a")
    .split(",").map { it.trim() }

// Release signing: keystore.properties (never committed) holds storeFile, storePassword,
// keyAlias and keyPassword. Without it the release build is unsigned, which is what F-Droid
// expects; -PdebugSigned signs with the debug key for local testing.
val keystoreFile = rootProject.file("keystore.properties")
val keystore = Properties().apply { if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) } }

android {
    namespace = "app.fastdoc.viewer"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.fastdoc.viewer"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        ndk { abiFilters += targetAbis }
    }

    signingConfigs {
        if (keystoreFile.exists()) create("release") {
            storeFile = rootProject.file(keystore.getProperty("storeFile"))
            storePassword = keystore.getProperty("storePassword")
            keyAlias = keystore.getProperty("keyAlias")
            keyPassword = keystore.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = when {
                keystoreFile.exists() -> signingConfigs.getByName("release")
                hasProperty("debugSigned") -> signingConfigs.getByName("debug")
                else -> null
            }
        }
    }

    // No dependency metadata block in the APK: F-Droid can't read it (it's encrypted for Google).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { buildConfig = false }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("com.artifex.mupdf:fitz:1.28.5")
}
