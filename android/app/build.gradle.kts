plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.lensbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.lensbridge"
        // 29: Camera2 SessionConfiguration, MediaCodec KEY_MAX_B_FRAMES, 발열 리스너
        // 프리뷰 EIS(PREVIEW_STABILIZATION)는 33+ 기기에서만 런타임으로 켠다
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
