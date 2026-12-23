# Third-party notices

The MIT license in this repository covers the KoreaAITel Voice and Verify SDKs and sample code. Third-party projects retain their own licenses.

## SDK dependencies

The Maven archive contains the SDK, its sources and dependency metadata. Gradle resolves the following dependencies separately.

| Dependency | License or notices |
| --- | --- |
| [WebRTC Android](https://github.com/webrtc-sdk/android) 150.7871.09 | [WebRTC BSD 3-Clause](https://webrtc.googlesource.com/src/+/refs/heads/main/LICENSE), [patent grant](https://webrtc.googlesource.com/src/+/refs/heads/main/PATENTS), [third-party notices](https://webrtc.googlesource.com/src/+/refs/heads/main/third_party/) |
| [AndroidX Core and Core-Telecom](https://android.googlesource.com/platform/frameworks/support/+/androidx-main/) | [Apache 2.0](https://android.googlesource.com/platform/frameworks/support/+/androidx-main/LICENSE.txt) |
| [Kotlin standard library](https://github.com/JetBrains/kotlin) | [Apache 2.0](https://github.com/JetBrains/kotlin/blob/master/license/LICENSE.txt) |
| [OkHttp](https://github.com/square/okhttp) | [Apache 2.0](https://github.com/square/okhttp/blob/master/LICENSE.txt) |
| [Kotlin coroutines](https://github.com/Kotlin/kotlinx.coroutines) | [Apache 2.0](https://github.com/Kotlin/kotlinx.coroutines/blob/master/LICENSE.txt) |
| [Kotlin serialization](https://github.com/Kotlin/kotlinx.serialization) | [Apache 2.0](https://github.com/Kotlin/kotlinx.serialization/blob/master/LICENSE.txt) |

## Build and sample

The Gradle wrapper includes a copy of the [Gradle license](https://github.com/gradle/gradle/blob/master/LICENSE) in its JAR. The sample uses [AndroidX](https://android.googlesource.com/platform/frameworks/support/+/androidx-main/LICENSE.txt) and [Firebase Messaging](https://github.com/firebase/firebase-android-sdk), including their transitive dependencies. These are not part of the SDK Maven archive.

Before distributing an application, review the license and notice files for the exact dependency versions in your build, including the native WebRTC binary and its incorporated third-party components. This overview does not replace those files.
