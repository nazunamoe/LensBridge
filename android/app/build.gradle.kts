plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseKeystore: String? = System.getenv("LB_RELEASE_KEYSTORE")?.takeIf { it.isNotBlank() }

android {
    namespace = "app.lensbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.lensbridge"
        // 29: Camera2 SessionConfiguration, MediaCodec KEY_MAX_B_FRAMES, 발열 리스너
        // 프리뷰 EIS(PREVIEW_STABILIZATION)는 33+ 기기에서만 런타임으로 켠다
        minSdk = 29
        targetSdk = 35
        // CI 빌드는 2026-01-01부터 지난 분을 versionCode로 써서 빌드마다 올라가게 하고, versionName에 커밋을 붙인다.
        // 실행 번호(GITHUB_RUN_NUMBER)는 워크플로마다 따로 세므로 쓰지 않는다: 배포(release.yml) APK의 번호가
        // 평소 빌드보다 낮아져 "다운그레이드"로 설치가 거부된다.
        // 폰에 어느 빌드가 깔렸는지 OBS 로그(앱 버전)로 바로 알 수 있다.
        versionCode = if (System.getenv("GITHUB_ACTIONS") == "true")
            ((System.currentTimeMillis() - 1_767_225_600_000L) / 60_000L).toInt() else 1
        // 태그 배포(release.yml)는 LB_VERSION(예: 0.2.0)을 그대로 쓴다
        versionName = System.getenv("LB_VERSION")?.takeIf { it.isNotBlank() }
            ?: ("0.1.0" + (System.getenv("GITHUB_SHA")?.take(7)?.let { "+$it" } ?: "-local"))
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
        // 배포용 키: 저장소에는 두지 않는다. CI가 GitHub 시크릿(LB_RELEASE_*)을 풀어 경로와 비밀번호를 넘긴다.
        // 디버그 키는 저장소에 공개돼 있어서 누구나 같은 서명으로 "업데이트"를 만들 수 있으므로 배포에 쓰지 않는다.
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storeType = "pkcs12"
                storePassword = System.getenv("LB_RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("LB_RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("LB_RELEASE_KEY_PASSWORD") ?: System.getenv("LB_RELEASE_STORE_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            isDebuggable = false // 배포본은 run-as·디버거 연결을 막는다
            if (releaseKeystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true // Robolectric이 테마·문자열을 읽게
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
