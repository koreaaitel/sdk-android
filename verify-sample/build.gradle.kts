plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.koreaaitel.verifysample"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.koreaaitel.verifysample"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0-preview.1"
    }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":verify"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
}
