plugins {
  id("voice.library")
}

dependencies {
  implementation(libs.media3.exoplayer)
  implementation(libs.media3.extractor)

  testImplementation(libs.media3.datasource)
  testImplementation(libs.media3.testUtils.core)
}
