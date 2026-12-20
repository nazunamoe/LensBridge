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
        // CI 빌드는 실행 번호를 versionCode로 써서 빌드마다 올라가게 하고, versionName에 커밋을 붙인다.
        // 폰에 어느 빌드가 깔렸는지 OBS 로그(앱 버전)로 바로 알 수 있다.
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "0.1.0" + (System.getenv("GITHUB_SHA")?.take(7)?.let { "+$it" } ?: "-local")
    }

    // 디버그 서명 키를 저장소에 고정한다. CI 러너마다 새 키가 만들어지면 서명이 달라져
    // 폰에서 앱을 지우지 않고는 업데이트할 수 없기 때문이다. (디버그 전용 키, 배포용 아님)
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storeType = "pkcs12"
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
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
