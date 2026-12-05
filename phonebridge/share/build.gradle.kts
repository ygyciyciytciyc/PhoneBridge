plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}
android {
    sourceSets.getByName("androidTest").kotlin.srcDir(rootProject.file("sharing/device-tests"))
    sourceSets.getByName("androidTest").java.srcDir(rootProject.file("sharing/device-tests"))
    namespace = "dev.localworkbench.phonebridge.share"
    compileSdk { version = release(37) { minorApiLevel = 0 } }
    defaultConfig {
        applicationId = "dev.localworkbench.phonebridge.share"
        minSdk = 35
        targetSdk = 37
        versionCode = 10
        versionName = "2.0.0-beta-preview"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(project(":sharing"))
    implementation(platform(libs.compose.bom))
    implementation(libs.activity.compose)
    implementation(libs.json)
    implementation(libs.coroutines)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test)
    androidTestImplementation(libs.test.android.junit)
    androidTestImplementation(libs.test.runner)
}
