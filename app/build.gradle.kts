import java.io.File

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

val resolvedVersionName = providers.gradleProperty("appVersionName")
  .orElse(providers.environmentVariable("APP_VERSION_NAME"))
  .orNull
  ?.takeIf { it.isNotBlank() }
  ?: "0.2.0"

val resolvedVersionCode = providers.gradleProperty("appVersionCode")
  .orElse(providers.environmentVariable("APP_VERSION_CODE"))
  .orNull
  ?.toIntOrNull()
  ?.coerceAtLeast(1)
  ?: 200

val releaseKeystorePath = providers.gradleProperty("nyanKeystorePath")
  .orElse(providers.environmentVariable("NYAN_KEYSTORE_PATH"))
  .orNull
  ?.takeIf { it.isNotBlank() }

val releaseKeystorePassword = providers.gradleProperty("nyanKeystorePassword")
  .orElse(providers.environmentVariable("NYAN_KEYSTORE_PASSWORD"))
  .orNull
  ?.takeIf { it.isNotBlank() }

val releaseKeyAlias = providers.gradleProperty("nyanKeyAlias")
  .orElse(providers.environmentVariable("NYAN_KEY_ALIAS"))
  .orNull
  ?.takeIf { it.isNotBlank() }

val releaseKeyPassword = providers.gradleProperty("nyanKeyPassword")
  .orElse(providers.environmentVariable("NYAN_KEY_PASSWORD"))
  .orNull
  ?.takeIf { it.isNotBlank() }

val hasReleaseSigning = releaseKeystorePath != null &&
  releaseKeystorePassword != null &&
  releaseKeyAlias != null &&
  releaseKeyPassword != null &&
  File(releaseKeystorePath).isFile

val fallbackDebugSigning = providers.gradleProperty("nyanReleaseFallbackDebugSign")
  .orElse(providers.environmentVariable("NYAN_RELEASE_FALLBACK_DEBUG_SIGN"))
  .orNull
  ?.equals("true", ignoreCase = true) == true

android {
  namespace = "com.nyandesk.android"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.nyandesk.android"
    minSdk = 26
    targetSdk = 36
    versionCode = resolvedVersionCode
    versionName = resolvedVersionName
  }

  signingConfigs {
    if (hasReleaseSigning) {
      create("release") {
        storeFile = File(releaseKeystorePath!!)
        storePassword = releaseKeystorePassword
        keyAlias = releaseKeyAlias
        keyPassword = releaseKeyPassword
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      if (hasReleaseSigning) {
        signingConfig = signingConfigs.getByName("release")
      } else if (fallbackDebugSigning) {
        signingConfig = signingConfigs.getByName("debug")
      }
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    compose = true
    aidl = false
    buildConfig = true
    shaders = false
  }

  testOptions {
    unitTests.isReturnDefaultValues = true
  }

  packaging {
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android & Coroutines
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.kotlinx.coroutines.android)

  // Lifecycle + Compose ViewModel
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Jetpack Compose + Material Design 3
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.extended)

  // Debug & UI Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local Unit Tests
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented Tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)
}
