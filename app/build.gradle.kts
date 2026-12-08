plugins {
    id("com.android.application")
}

val sofachromeGeneratedRes = layout.buildDirectory.dir("generated/res/sofachrome")
val extractSofachromeFonts by tasks.registering {
    val fontArchiveDir = layout.projectDirectory.dir("src/main/fonts-compressed")
    inputs.dir(fontArchiveDir)
    outputs.dir(sofachromeGeneratedRes)
    doLast {
        val outputDir = sofachromeGeneratedRes.get().dir("font").asFile
        outputDir.mkdirs()
        val fontParts = fontArchiveDir.asFile.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".b64") }
            .orEmpty()
            .groupBy { it.name.substringBefore(".part") }
        fontParts.forEach { (fontName, parts) ->
            val encoded = parts.sortedBy { it.name }.joinToString("") { it.readText().trim() }
            val compressed = java.util.Base64.getDecoder().decode(encoded)
            val target = File(outputDir, "$fontName.otf")
            java.util.zip.GZIPInputStream(compressed.inputStream()).use { input ->
                target.outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }
        check(File(outputDir, "sofachrome_regular.otf").isFile &&
            File(outputDir, "sofachrome_italic.otf").isFile) {
            "Both Sofachrome regular and italic font archives must be present."
        }
    }
}

android {
    sourceSets.getByName("main").res.srcDir(sofachromeGeneratedRes)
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

tasks.named("preBuild").configure {
    dependsOn(extractSofachromeFonts)
}

dependencies {
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
