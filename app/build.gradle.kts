plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.ember.browser"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.ember.browser"
        minSdk = 26
        targetSdk = 35
        versionCode = 43
        versionName = "0.9.15.17"
    }

    // Releases are signed with the Orion key (the phone's debug keystore). Where that file lives is set
    // outside the repo: `orionKeystore=/path/to/keystore` in ~/.gradle/gradle.properties. Without it
    // (on the phone, where it is the default debug keystore) the debug key is used, as before.
    val orionKeystore = (findProperty("orionKeystore") as String?)?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (orionKeystore != null) create("orion") {
            storeFile = orionKeystore
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        // Debug installs next to the real Orion (own package, own data), for testing.
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("orion") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = false } }
    // One small APK per CPU type (arm64 is what nearly all current phones use) + a universal one.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.core:core:1.13.1") // FileProvider for downloaded files
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
