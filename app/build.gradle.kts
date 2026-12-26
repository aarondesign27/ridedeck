plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.ridedeck"
    compileSdk = 34
    defaultConfig {
        applicationId = "app.ridedeck"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }
    signingConfigs {
        // A personal sideloading key, not a store key. Updates must be signed with the same file.
        create("sideload") {
            storeFile = rootProject.file("ridedeck.jks")
            storePassword = "ridedeck-local"
            keyAlias = "ridedeck"
            keyPassword = "ridedeck-local"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sideload")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
