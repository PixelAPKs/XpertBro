import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// Release signing comes from the git-ignored local.properties (release.storeFile, release.storePassword,
// release.keyAlias, release.keyPassword). Without them the release build is simply left unsigned.
val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "com.xpertxyz.xpertbro"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.xpertxyz.xpertbro"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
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

// No dependencies on purpose: Activity + system WebView only.
