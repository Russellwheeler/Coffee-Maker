plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uk.russ.coffeemaker"
    compileSdk = 34

    defaultConfig {
        applicationId = "uk.russ.coffeemaker"
        minSdk = 26
        targetSdk = 34
        versionCode = 12
        versionName = "1.2"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("coffeemaker.keystore")
            storePassword = "teamaker"
            keyAlias = "teamaker"
            keyPassword = "teamaker"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        abortOnError = false
    }
}
