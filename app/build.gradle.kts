plugins {
    id("com.android.application")
}

android {
    namespace = "com.soultechnologies.soulread"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.soultechnologies.soulread"
        minSdk = 26
        targetSdk = 36
        versionCode = 12
        versionName = "3.1.0"

        // libVLC ships four architectures and this phone is 64-bit ARM; carrying the other
        // three would triple the download for nothing.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            // The keystore and its password come from the build environment (GitHub secrets).
            // They are never committed: a public keystore lets anyone sign an update Android accepts.
            val ks = rootProject.file("signing/soulread.jks")
            val pass = System.getenv("SIGNING_STORE_PASS")
            if (ks.exists() && !pass.isNullOrBlank()) {
                storeFile = ks
                storePassword = pass
                keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "soulread"
                keyPassword = pass
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
        }
        release {
            isMinifyEnabled = false
            val release = signingConfigs.getByName("release")
            signingConfig = if (release.storeFile != null) release else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        encoding = "UTF-8"
    }

    lint {
        abortOnError = false
    }

    packaging {
        // Compressed in the APK: the libraries are 50 MB on their own, and 22 MB is a
        // download he can make on a phone.
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    // The second player, LGPL v2.1: it opens what the phone's own decoders refuse - AVI with
    // DivX, WMV, AC3 and DTS sound. The built-in player stays the default.
    implementation("org.videolan.android:libvlc-all:3.6.5")
}
