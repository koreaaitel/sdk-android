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
    // 출시 빌드처럼 코드를 줄이고 이름을 바꿔도 SDK 가 빌드되는지 본다.
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "keep.pro")
        }
    }
}

dependencies {
    implementation("com.koreaaitel:voice:0.2.0")
    implementation("com.koreaaitel:verify:0.2.0")
    testImplementation("junit:junit:4.13.2")
}
