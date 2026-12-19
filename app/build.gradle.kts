plugins {
    id("com.android.application")
}

android {
    namespace = "com.soultechnologies.soulread"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.soultechnologies.soulread"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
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
