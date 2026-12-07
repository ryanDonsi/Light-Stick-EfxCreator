plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.efxcreator"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.efxcreator"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // 설치된 앱이 어떤 빌드인지 구분할 수 있게 배포할 때마다 올린다
        versionCode = 2
        versionName = "1.1"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
            // 난독화와 코드/리소스 축소. 규칙은 proguard-rules.pro (Gson 저장 모델과 LightStick SDK 유지)
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // 릴리스와 같은 설정(난독화 포함)이지만 디버그 키로 서명해서 기기에 바로 설치해 볼 수 있는 테스트용 빌드.
        // 스토어에 올리거나 배포하는 용도로 쓰지 않는다 (배포는 release 를 업로드 키로 서명해서 쓴다).
        create("releaseTest") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Lint 설정 - LightStick SDK의 오래된 lint.jar 경고 무시
    // ──────────────────────────────────────────────────────────────
    lint {
        // 에러로 빌드 중단하지 않음
        abortOnError = false

        // 의존성 Lint 체크 비활성화 (SDK의 lint.jar 무시)
        checkDependencies = false

        // 경고를 에러로 처리하지 않음
        warningsAsErrors = false

        // 경고를 숨기지 않는다 (빌드는 멈추지 않지만 lint 결과에서 확인할 수 있게)
        quiet = false
    }
}

dependencies {
    // ⭐ LightStick SDK (AAR 파일)
    implementation(files("libs/lightstick-sdk-2.300.0.aar"))
    // SDK 2.300.0 의 릴레이/중계기 SMP OTA 에 필요 (SDK 는 compileOnly 로 참조)
    implementation("no.nordicsemi.android:mcumgr-ble:2.2.1")

    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    // Compose BOM
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // ViewModel
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Gson
    implementation(libs.gson)

    // DocumentFile (SAF)
    implementation(libs.androidx.documentfile)

    // Unit tests (JVM): 저장/타임라인 계산 로직
    testImplementation(libs.junit)

    // Debug
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}