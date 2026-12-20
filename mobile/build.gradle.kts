import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// Release signing comes from the git-ignored local.properties, as in :tv.
val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "com.xpertxyz.xpertbro"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        // The same app as :tv on Google Play: phones get this remote, TVs get the browser.
        applicationId = "com.xpertxyz.xpertbro"
        minSdk = 28
        targetSdk = 37
        // Play needs every bundle of one app to have its own version code. Phone builds count from
        // 1_000_000 so they never collide with the TV's, and win on a device that could take either.
        versionCode = 1_000_001
        versionName = "1.0"
    }

    local.getProperty("release.storeFile")?.let { store ->
        signingConfigs.create("release") {
            storeFile = file(store)
            storePassword = local.getProperty("release.storePassword")
            keyAlias = local.getProperty("release.keyAlias")
            keyPassword = local.getProperty("release.keyPassword")
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            optimization {
                enable = true
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// No dependencies on purpose, like :tv: one Activity, platform views, a socket.
