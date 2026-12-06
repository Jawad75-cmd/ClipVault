plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.clipvault.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.clipvault.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 155
        versionName = "1.0"
        testInstrumentationRunner = "com.clipvault.android.BatchOneInstrumentation"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        create("batchOne") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".batchonetest"
            matchingFallbacks += listOf("debug")
        }
    }
    testBuildType = "batchOne"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")
}
