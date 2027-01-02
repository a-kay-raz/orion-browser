import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Load release signing settings outside git: keystore.properties, ~/.gradle/gradle.properties,
// or ORION_* environment variables. Release packaging fails fast if any value is missing.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use(::load)
}
fun signingProp(propKey: String, envKey: String): String? =
    (keystoreProps.getProperty(propKey)
        ?: findProperty(propKey) as String?
        ?: System.getenv(envKey))?.takeIf { it.isNotBlank() }

val orionKeystore = signingProp("orionKeystore", "ORION_KEYSTORE")
    ?.let { file(it) }?.takeIf { it.exists() }
val orionStorePassword = signingProp("orionStorePassword", "ORION_STORE_PASSWORD")
val orionKeyAlias = signingProp("orionKeyAlias", "ORION_KEY_ALIAS")
val orionKeyPassword = signingProp("orionKeyPassword", "ORION_KEY_PASSWORD")
val hasOrionSigning = orionKeystore != null &&
    orionStorePassword != null &&
    orionKeyAlias != null &&
    orionKeyPassword != null

android {
    namespace = "app.ember.browser"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.ember.browser"
        minSdk = 26
        targetSdk = 35
        versionCode = 79
        versionName = "1.2.1.53"
    }

    signingConfigs {
        if (hasOrionSigning) create("orion") {
            storeFile = orionKeystore
            storePassword = orionStorePassword
            keyAlias = orionKeyAlias
            keyPassword = orionKeyPassword
        }
    }

    buildTypes {
        // Debug installs next to the real Orion (own package, own data), for testing.
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
        // Separate test package (app.ember.browser.navtest) that can coexist with the .dev build.
        create("navtest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".navtest"
            versionNameSuffix = "-navtest"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasOrionSigning) {
                signingConfig = signingConfigs.getByName("orion")
            }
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
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.core:core:1.13.1") // FileProvider for downloaded files
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}

gradle.taskGraph.whenReady {
    val wantsReleasePackage = allTasks.any { t ->
        t.project == project &&
            t.name.contains("Release") &&
            (t.name.startsWith("assemble") ||
                t.name.startsWith("bundle") ||
                t.name.startsWith("package") ||
                t.name.startsWith("validateSigning"))
    }
    if (wantsReleasePackage && !hasOrionSigning) {
        throw GradleException(
            "Missing release signing config. Set orionKeystore, orionStorePassword, " +
                "orionKeyAlias, and orionKeyPassword in keystore.properties, " +
                "~/.gradle/gradle.properties, or env vars (ORION_KEYSTORE, " +
                "ORION_STORE_PASSWORD, ORION_KEY_ALIAS, ORION_KEY_PASSWORD)."
        )
    }
}
