import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val updateUrl = (project.findProperty("QP_UPDATE_URL") as String?) ?: ""
val updatePubKey = (project.findProperty("QP_UPDATE_PUBKEY") as String?) ?: ""
// Signing: create keystore.properties next to settings.gradle.kts (storeFile, storePassword, keyAlias, keyPassword).
// Keep the SAME keystore for every release, otherwise Android refuses to install an update over the old app.
val ks = Properties().also { p -> rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { p.load(it) } }

android {
    namespace = "com.queueposter.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.queueposter.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1                 // raise by one for every APK you publish
        versionName = "1.35.0"          // the extension version this build is based on
        buildConfigField("String", "UPDATE_URL", "\"$updateUrl\"")
        buildConfigField("String", "UPDATE_PUBKEY", "\"$updatePubKey\"")
    }
    buildFeatures { buildConfig = true }

    signingConfigs {
        if (ks.containsKey("storeFile")) create("release") {
            storeFile = rootProject.file(ks.getProperty("storeFile"))
            storePassword = ks.getProperty("storePassword")
            keyAlias = ks.getProperty("keyAlias")
            keyPassword = ks.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false     // the app is small; no shrinking keeps the JS bridge methods safe
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
}
