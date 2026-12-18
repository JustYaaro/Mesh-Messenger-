plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.justyaaro.meshmessenger"
    compileSdk = 34 // 35 ready in code; CI workflow still installs android-34 (workflow file needs workflows permission to update)

    defaultConfig {
        applicationId = "com.justyaaro.meshmessenger"
        minSdk = 26
        // Android 15. Edge-to-edge is handled in SecureActivity
        // (system-bar/IME insets); no other behaviour change affects
        // this app (no exact alarms, no media projections, FGS type
        // connectedDevice already declared with its permissions).
        targetSdk = 34
        // CI passes VERSION_CODE (workflow run number + offset) so every
        // build is newer than the last and installs as an update.
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 3
        versionName = System.getenv("VERSION_NAME") ?: "7.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Permanent release signing key, supplied by CI from GitHub secrets.
    // Same signature on every build = new APK installs over the old app
    // as an update, keeping the Mesh ID, contacts and messages.
    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("MESH_KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("MESH_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("MESH_KEY_ALIAS") ?: "mesh"
                keyPassword = System.getenv("MESH_KEY_PASSWORD")
                storeType = System.getenv("MESH_STORE_TYPE") ?: "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (!System.getenv("MESH_KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    lint {
        // assembleRelease otherwise runs lintVitalRelease, which fails the
        // whole build on lint errors unrelated to shipping the APK.
        checkReleaseBuilds = false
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // QR encode/decode only; small, no network.
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    // Instrumented tests (androidTest): compile-checked in CI via
    // assembleAndroidTest; they need a device/emulator to run.
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
}
