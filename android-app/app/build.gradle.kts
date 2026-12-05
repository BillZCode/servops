plugins {
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.vpsops.console"
  compileSdk = 35

  defaultConfig {
    applicationId = "com.vpsops.console"
    minSdk = 24
    targetSdk = 35
    versionCode = 1
    versionName = "1.0.0"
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

  buildFeatures {
    compose = false
    aidl = false
    buildConfig = false
    shaders = false
  }
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  implementation(libs.jsch)
  implementation(libs.eddsa)
}
