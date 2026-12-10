import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.jetbrains.kotlin.android)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "com.trustinhong.claudeglasses"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.trustinhong.claudeglasses"
    minSdk = 31
    targetSdk = 35
    // GitHub Actions가 빌드 번호를 넣어 줍니다 (업데이트 설치가 되도록).
    versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
    versionName = "0.1." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")

    // Meta AI 앱의 개발자 모드에서는 비워 둬도 됩니다.
    manifestPlaceholders["mwdat_application_id"] = ""
    manifestPlaceholders["mwdat_client_token"] = ""

    // 갤럭시 A25 등 요즘 폰은 모두 arm64 → 다른 CPU용 파일은 빼서 용량을 줄입니다.
    ndk { abiFilters += "arm64-v8a" }
  }

  signingConfigs {
    // 항상 같은 키로 서명해야 새 버전을 덮어서 설치할 수 있습니다.
    getByName("debug") {
      storeFile = file("debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
      enableV1Signing = true
      enableV2Signing = true
      enableV3Signing = true
    }
  }

  buildTypes {
    debug { signingConfig = signingConfigs.getByName("debug") }
    // 실제 설치용: 디버그 기능을 뺀 일반 앱 (코드 축소는 하지 않음)
    release {
      isMinifyEnabled = false
      isDebuggable = false
      signingConfig = signingConfigs.getByName("debug")
    }
  }

  buildFeatures { compose = true }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  packaging {
    resources {
      excludes += setOf(
          "/META-INF/{AL2.0,LGPL2.1}",
          "META-INF/DEPENDENCIES",
          "META-INF/LICENSE*",
          "META-INF/NOTICE*",
          "META-INF/INDEX.LIST",
          "META-INF/native-image/**",
      )
    }
  }
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

dependencies {
  implementation(libs.androidx.activity.compose)
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.material3)
  implementation(libs.androidx.material.icons.extended)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.exifinterface)
  implementation(libs.mwdat.core)
  implementation(libs.mwdat.camera)
  implementation(libs.mwdat.inputs)
}
