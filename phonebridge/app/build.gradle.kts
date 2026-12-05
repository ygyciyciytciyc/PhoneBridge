plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
    alias(libs.plugins.serialization)
}

android {
    sourceSets.getByName("androidTest").kotlin.srcDir(rootProject.file("sharing/device-tests"))
    sourceSets.getByName("androidTest").java.srcDir(rootProject.file("sharing/device-tests"))
    namespace = "dev.localworkbench.phonebridge"
    compileSdk { version = release(37) { minorApiLevel = 0 } }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "dev.localworkbench.phonebridge"
        minSdk = 35
        targetSdk = 37
        versionCode = 11
        versionName = "2.0.0-beta-preview"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}
kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":sharing"))
    val compose = platform(libs.compose.bom)
    implementation(compose)
    implementation(libs.activity.compose)
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.datastore)
    implementation(libs.okhttp.core)
    implementation(libs.json)
    implementation(libs.coroutines)
    implementation(libs.libphone)
    testImplementation(libs.test.junit)
    androidTestImplementation(compose)
    androidTestImplementation(libs.compose.ui.test)
    androidTestImplementation(libs.test.android.junit)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.espresso)
    androidTestImplementation(libs.okhttp.tls)
}
