plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    `maven-publish`
}

group = "com.koreaaitel"
version = "0.2.0"

android {
    namespace = "com.koreaaitel.verify"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    publishing { singleVariant("release") { withSourcesJar() } }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "verify"
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("KoreaAITel Verify Android SDK")
                description.set("Caller-number registration and per-call authorization for Android")
                url.set("https://github.com/koreaaitel/sdk-android")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://github.com/koreaaitel/sdk-android/blob/v${project.version}/LICENSE")
                    }
                }
            }
        }
    }
    repositories {
        maven {
            name = "bundle"
            url = layout.buildDirectory.dir("repository").get().asFile.toURI()
        }
    }
}
