plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val configured = file("google-services.json").isFile
if (configured) apply(plugin = "com.google.gms.google-services")

android {
    namespace = "com.koreaaitel.voicesample"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.koreaaitel.voicesample"
        minSdk = 26
        targetSdk = 37
        versionCode = 3
        versionName = "0.2.0"
        buildConfigField("boolean", "FCM_CONFIGURED", configured.toString())
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":voice"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation(platform("com.google.firebase:firebase-bom:35.1.0"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("androidx.core:core-telecom:1.1.0")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    testImplementation("junit:junit:4.13.2")
}
