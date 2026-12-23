plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    `maven-publish`
}

group = "com.koreaaitel"
version = "0.2.0"

android {
    namespace = "com.koreaaitel.voice"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }
    publishing {
        singleVariant("release") { withSourcesJar() }
    }
}

dependencies {
    api("io.github.webrtc-sdk:android:150.7871.09") {
        version { strictly("150.7871.09") }
    }
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.core:core-telecom:1.1.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

val repositoryDir = layout.buildDirectory.dir("repository")
val repositoryUrl = "https://github.com/koreaaitel/sdk-android"

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "voice"
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("KoreaAITel Voice Android SDK")
                description.set("SIP over WebSocket and WebRTC audio for Android")
                url.set(repositoryUrl)
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("$repositoryUrl/blob/v${project.version}/LICENSE")
                    }
                }
                scm {
                    url.set(repositoryUrl)
                    connection.set("scm:git:$repositoryUrl.git")
                    tag.set("v${project.version}")
                }
            }
        }
    }
    repositories {
        maven {
            name = "bundle"
            url = repositoryDir.get().asFile.toURI()
        }
    }
}

tasks.register<Zip>("bundleMaven") {
    group = "distribution"
    description = "Build a local Maven repository ZIP for a GitHub release."
    dependsOn("publishReleasePublicationToBundleRepository", ":verify:publishReleasePublicationToBundleRepository")
    archiveFileName.set("KoreaAITel-android-maven-${project.version}.zip")
    destinationDirectory.set(rootProject.layout.buildDirectory.dir("distributions"))
    into("koreaaitel-maven") {
        from(repositoryDir) { include("com/koreaaitel/voice/${project.version}/**") }
        from(rootProject.file("verify/build/repository")) { include("com/koreaaitel/verify/${project.version}/**") }
        from(rootProject.file("LICENSE"), rootProject.file("THIRD_PARTY_NOTICES.md"))
    }
}
