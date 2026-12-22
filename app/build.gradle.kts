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
        versionCode = 10
        versionName = "3.0.1-ntfs"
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
}
