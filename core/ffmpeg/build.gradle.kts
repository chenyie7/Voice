plugins {
  id("voice.library")
}

android {
  ndkVersion = "27.2.12479018"

  defaultConfig {
    ndk {
      abiFilters += listOf("arm64-v8a", "armeabi-v7a")
    }
  }

  externalNativeBuild {
    cmake {
      path = file("src/main/jni/CMakeLists.txt")
      version = "3.22.1+"
    }
  }
}

dependencies {
  implementation(projects.core.asf)
  implementation(libs.media3.exoplayer)
  implementation(libs.media3.extractor)
}
