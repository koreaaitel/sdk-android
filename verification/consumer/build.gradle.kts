plugins {
    id("com.android.application") version "9.5.0"
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
}

android {
    namespace = "demo.consumer"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
        targetSdk = 37
    }
}

dependencies {
    implementation("com.koreaaitel:voice:0.1.0")
    testImplementation("junit:junit:4.13.2")
}
