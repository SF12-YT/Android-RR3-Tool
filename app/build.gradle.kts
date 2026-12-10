plugins {
    id("com.android.application")
}

android {
    namespace = "com.sf12.rr3tool"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    signingConfigs {
        create("release") {
            // Values are supplied through local environment variables or GitHub Actions secrets.
            storeFile = file(System.getenv("RR3_RELEASE_KEYSTORE_PATH") ?: "missing-release-key.jks")
            storePassword = System.getenv("RR3_RELEASE_STORE_PASSWORD") ?: ""
            keyAlias = System.getenv("RR3_RELEASE_KEY_ALIAS") ?: ""
            keyPassword = System.getenv("RR3_RELEASE_KEY_PASSWORD") ?: ""
            enableV1Signing = true
            enableV2Signing = true
        }

        create("ciDebug") {
            storeFile = file("${System.getProperty("user.home")}/.android/rr3tool-debug.keystore")
            storePassword = "android"
            keyAlias = "rr3tooldebug"
            keyPassword = "android"
            // Explicitly include both Android signing schemes for broad installer compatibility.
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    defaultConfig {
        applicationId = "com.sf12.rr3tool"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "0.2.3"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("ciDebug")
        }
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Keep native libraries in the legacy extracted form. This is required
    // for compatibility with the manifest packaging mode on older Android
    // installers and avoids native-library extraction failures.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}


// Temporarily expose test diagnostics in CI while validating the telemetry model.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    testLogging {
        events("failed", "standardOut", "standardError")
        showStandardStreams = true
    }
}
