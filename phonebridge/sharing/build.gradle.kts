plugins {
    id("com.android.library")
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.serialization)
}
android {
    namespace = "dev.localworkbench.sharing"
    compileSdk { version = release(37) { minorApiLevel = 0 } }
    defaultConfig { minSdk = 35 }
    ndkVersion = "28.2.13676358"
    externalNativeBuild { ndkBuild { path = file("src/main/jni/Android.mk") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.activity.compose)
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.datastore)
    implementation(libs.okhttp.core)
    implementation(libs.webrtc)
    implementation(libs.json)
    implementation(libs.zxing.core)
    implementation(libs.zxing.embedded)
    implementation(libs.coroutines)
    testImplementation(libs.test.junit)
}
