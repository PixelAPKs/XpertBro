plugins {
    alias(libs.plugins.android.application)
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

    buildTypes {
        release {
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
