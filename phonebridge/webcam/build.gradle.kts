plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}
android {
    namespace = "dev.localworkbench.phonebridge.webcam"
    compileSdk { version = release(37) { minorApiLevel = 0 } }
    defaultConfig {
        applicationId = "dev.localworkbench.phonebridge.webcam"
        minSdk = 35
        targetSdk = 37
        versionCode = 2
        versionName = "2.0.0-beta-preview"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.activity.compose)
    implementation(libs.compose.material3)
    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.webrtc)
    implementation(libs.okhttp.tls)
    implementation(libs.coroutines)
    androidTestImplementation(libs.test.android.junit)
    androidTestImplementation(libs.test.runner)
}
