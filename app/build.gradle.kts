plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ilham.floatingbrowser"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ilham.floatingbrowser"
        minSdk = 26
        targetSdk = 33
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}


dependencies {
    // On-device Latin text recognition (covers Indonesian and other Latin-script text).
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
