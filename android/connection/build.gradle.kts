plugins {
  alias(libs.plugins.android.library)
}

android {
  namespace = "com.t273.mic.connection"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    minSdk = 26
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
}

dependencies {
  implementation(project(":core"))
  implementation(project(":protocol"))
  implementation(project(":security"))
  implementation(project(":transport"))
  implementation(project(":audio"))
  implementation(project(":settings"))
  implementation(project(":diagnostics"))
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.coroutines.android)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
}
