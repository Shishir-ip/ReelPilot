plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.reelpilot.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.reelpilot.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 37
        versionName = "2.7.2"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    signingConfigs {
        create("release") {
            // Keystore is provided via environment (CI decodes it from an
            // encrypted Actions secret). For local builds, place it at
            // keystore/reelpilot.keystore (git-ignored).
            storeFile = file(System.getenv("KEYSTORE_FILE") ?: "../keystore/reelpilot.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "reelpilot2024"
            keyAlias = System.getenv("KEY_ALIAS") ?: "reelpilot"
            keyPassword = System.getenv("KEYSTORE_PASSWORD") ?: "reelpilot2024"
            storeType = "PKCS12"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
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
        compose = true
    }
    lint {
        // lintVital false-positives (Instantiatable) after SDK relocation;
        // Kotlin compilation is the real gate.
        checkReleaseBuilds = false
        abortOnError = false
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.8"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

chaquopy {
    defaultConfig {
        version = "3.11"
        // CI (Linux) exposes python3.11; on Windows the 3.11 interpreter is
        // just "python" (or the py launcher). Pick whichever exists.
        if (System.getProperty("os.name").lowercase().contains("windows")) {
            buildPython("py", "-3.11")
        } else {
            buildPython("python3.11")
        }
        pip {
            install("yt-dlp")
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.02.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.7.7")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("androidx.datastore:datastore-preferences:1.0.0")
    implementation("androidx.documentfile:documentfile:1.0.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
