plugins {
    id("com.android.application")
}

android {
    namespace = "com.sf12.rr3tool"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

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

    signingConfigs {
        create("release") {
            storeFile = file("release-key.jks")
            storePassword = System.getenv("RI_PWD")
                ?: throw GradleException("Missing RI_PWD signing secret")
            keyPassword = System.getenv("RI_PWD2")
                ?: throw GradleException("Missing RI_PWD2 signing secret")
            keyAlias = System.getenv("RI_ALIAS")
                ?: throw GradleException("Missing RI_ALIAS signing secret")
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("release")
        }
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
