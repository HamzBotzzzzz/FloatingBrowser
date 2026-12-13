plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---------------------------------------------------------------------------
// Stage 11C: AdMob. Build DEBUG SELALU memakai ID uji resmi Google (aman, tidak menghasilkan
// impresi/klik riil). Build RELEASE memakai ID live HANYA bila diberikan lewat Gradle property
// (-PADMOB_APP_ID=... -PADMOB_REWARDED_UNIT_ID=... atau ~/.gradle/gradle.properties);
// bila tidak diberikan, RELEASE juga jatuh ke ID uji. ID live TIDAK ditulis di source repo.
// App ID & ad unit ID bukan secret, tetapi jangan di-commit sebelum siap rilis.
// ---------------------------------------------------------------------------
val admobTestAppId = "ca-app-pub-3940256099942544~3347511713"
val admobTestRewardedUnitId = "ca-app-pub-3940256099942544/5224354917"
val admobLiveAppId = (project.findProperty("ADMOB_APP_ID") as String?)?.trim().orEmpty()
val admobLiveRewardedUnitId = (project.findProperty("ADMOB_REWARDED_UNIT_ID") as String?)?.trim().orEmpty()
val useLiveAds = admobLiveAppId.isNotEmpty() && admobLiveRewardedUnitId.isNotEmpty()

android {
    namespace = "com.ilham.floatingbrowser"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ilham.floatingbrowser"
        minSdk = 26
        targetSdk = 33
        versionCode = 1
        versionName = "0.1.0"
        manifestPlaceholders["admobAppId"] = admobTestAppId
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            manifestPlaceholders["admobAppId"] = admobTestAppId
            buildConfigField("String", "ADMOB_REWARDED_UNIT_ID", "\"$admobTestRewardedUnitId\"")
            buildConfigField("boolean", "ADS_ARE_TEST", "true")
        }
        getByName("release") {
            val appId = if (useLiveAds) admobLiveAppId else admobTestAppId
            val unitId = if (useLiveAds) admobLiveRewardedUnitId else admobTestRewardedUnitId
            manifestPlaceholders["admobAppId"] = appId
            buildConfigField("String", "ADMOB_REWARDED_UNIT_ID", "\"$unitId\"")
            buildConfigField("boolean", "ADS_ARE_TEST", (!useLiveAds).toString())
        }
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

    // Stage 11C: Google Mobile Ads SDK (AdMob). 23.6.0 dipilih sengaja: kompatibel dengan
    // compileSdk 34 + Kotlin 1.9.24 proyek ini. 24.1.0+ mewajibkan Kotlin 2.1, jadi TIDAK dipakai
    // agar tidak ada upgrade massal toolchain.
    implementation("com.google.android.gms:play-services-ads:23.6.0")
}
