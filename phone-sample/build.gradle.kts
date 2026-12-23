import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// phone-sample/config.properties 는 저장소에 올라가지 않는다. config.example 을 복사해 채운다.
val config = Properties().apply {
    val file = file("config.properties")
    (if (file.isFile) file else file("config.example")).inputStream().use(::load)
}
fun value(name: String) = config.getProperty(name, "").trim()

android {
    namespace = "com.koreaaitel.phonesample"
    compileSdk = 37
    defaultConfig {
        applicationId = value("APPLICATION_ID")
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "BACKEND_URL", "\"${value("BACKEND_URL")}\"")
        buildConfigField("String", "LOGIN_TOKEN", "\"${value("LOGIN_TOKEN")}\"")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":verify"))
    implementation(project(":voice"))
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
}
