plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Di GitHub Actions, nomor build dipakai sebagai versionCode supaya APK baru bisa menimpa yang lama.
val runNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

android {
    namespace = "com.poco.procam"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.poco.procam"
        minSdk = 31
        targetSdk = 35
        versionCode = runNumber
        versionName = "1.$runNumber"
        // HP target (Dimensity 8500) arm64; membuang ABI lain memperkecil APK secara drastis.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // Keystore tetap, supaya setiap build bisa meng-update aplikasi yang sudah terpasang
    // (izin Shizuku dan pengaturan tidak hilang).
    signingConfigs {
        create("vcam") {
            storeFile = file("vcam.keystore")
            storePassword = "vcamvcam"
            keyAlias = "vcam"
            keyPassword = "vcamvcam"
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("vcam")
            isMinifyEnabled = false
        }
        debug {
            signingConfig = signingConfigs.getByName("vcam")
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    buildFeatures {
        aidl = true
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Potret: segmentasi orang di perangkat (model sudah termasuk di APK)
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    implementation("com.google.android.gms:play-services-tasks:18.2.0")
}
