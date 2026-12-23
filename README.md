# KoreaAITel Android SDK

**v0.2.0 프리뷰** · Android 8.0(API 26) 이상 · Kotlin

한국AI통신 전화를 Android 앱에 넣는 SDK입니다.

- 사용자의 010 번호로 전화 걸기: [연동 문서](docs/caller-number-calls.md), [예제 앱](phone-sample/README.md)
- 070 번호로 걸려 온 전화 받기: 이 문서의 아래 내용

`verify`는 번호 등록과 통화 허가를, `voice`는 통화를 맡습니다.

## 070 전화 받기

SDK가 SIP 등록과 WebRTC 오디오를 처리합니다. 앱은 Firebase 메시지를 전달하고 Core-Telecom과 통화 알림으로 받기·거절·종료를 연결합니다.

- [앱 서버 연동 가이드](docs/integration.md)에서 번호와 설치별 수신 자격 발급 절차를 확인하세요.
- [샘플 앱](sample/README.md)은 Firebase 설정 없이 모의 수신 화면을 실행할 수 있습니다.
- [독립 설치 예제](verification/consumer)는 배포 ZIP의 Maven 좌표만 참조합니다.

## 앱에 설치

1. [v0.2.0 릴리스](https://github.com/koreaaitel/sdk-android/releases/tag/v0.2.0)의 `KoreaAITel-android-maven-0.2.0.zip`을 앱 프로젝트의 `vendor/`에 풉니다. `vendor/koreaaitel-maven/com/koreaaitel/` 아래에 `voice`와 `verify`가 있어야 합니다.
2. 앱의 `settings.gradle.kts`에서 기존 저장소 설정에 이 로컬 Maven 저장소를 추가합니다. Google과 Maven Central은 SDK의 의존성을 내려받는 데 사용합니다.

```kotlin
dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri("vendor/koreaaitel-maven") } }
            filter { includeGroup("com.koreaaitel") }
        }
        google()
        mavenCentral()
    }
}
```

3. 앱 모듈의 `build.gradle.kts`에 의존성을 추가합니다.

```kotlin
dependencies {
    implementation("com.koreaaitel:voice:0.2.0")
    implementation("com.koreaaitel:verify:0.2.0")   // 010 발신을 쓸 때
}
```

이 좌표는 ZIP에 포함된 Maven 저장소에서 해석됩니다. WebRTC, OkHttp, Kotlin 코루틴과 직렬화 라이브러리는 Gradle이 함께 설치합니다. WebRTC는 `io.github.webrtc-sdk:android:150.7871.09`로 고정돼 있습니다. 앱에서 다른 WebRTC 배포판을 쓰고 있다면 `org.webrtc` 클래스와 네이티브 라이브러리의 중복을 먼저 해결하세요.

## 기기 등록

서버가 이 설치에 발급한 JSON, 설치할 때 한 번 생성한 UUID와 최신 FCM 토큰을 사용합니다. `Application`에서 `WebRTCMediaEngine`을 하나만 만들고, 회선마다 아래 객체를 보관하세요.

```kotlin
import com.koreaaitel.voice.*
import java.util.UUID

class IncomingLine(
    json: String,
    installationId: UUID,
    media: WebRTCMediaEngine,
    delegate: VoiceClientDelegate,
    ice: List<VoiceIceServer> = emptyList(),
) {
    private val device = VoiceDeviceRegistration.fromJson(json, ice)
    val client = VoiceClient(device.credential, installationId, media).also {
        it.delegate = delegate
    }

    suspend fun register(token: String): Boolean {
        val result = client.register(device.pushBinding(token))
        return result is VoiceRegistrationState.Registered && result.pushSupported
    }

    fun receive(data: Map<String, String>, token: String): CallInvite? {
        val payload = VoicePushPayload.from(data) ?: return null
        if (!device.matchesLine(payload.line) || payload.isExpired) return null
        client.setPushBinding(device.pushBinding(token))
        return client.handleIncomingPush(data)?.takeIf { !it.isExpired && it.endReason == null }
    }
}
```

- `fromJson`은 발급 응답의 `sip.wsUrl`이 `wss://sip.koreaaitel.com:5063`과 일치할 때만 기본 설정으로 연결을 허용합니다. 전용 환경은 앱에서 사전에 확인한 고정 주소를 `expectedWebSocketUrl`로 지정합니다. 이 값은 수신한 JSON에서 복사하지 마세요.
- 서버가 발급한 계정별 `sip.realm`은 `<account>.sip.koreaaitel.com` 형식이며 `sip.aor`은 `<username>@<realm>`과 일치해야 합니다. 이 값을 WSS 호스트로 바꾸지 마세요.
- Firebase 프로젝트와 발급 응답의 `push.param`을 대조하세요. `register()`가 예외를 던지거나 `pushSupported`가 거짓이면 수신 가능으로 표시하지 마세요. 이 설치 자격은 앱을 열어 두더라도 푸시 승인이 필요합니다.
- FCM 데이터 메시지에서 `callUuid`로 중복을 제거하고, 프로세스가 다시 시작된 경우 저장한 기기 자격과 토큰을 복구한 뒤 `receive`를 호출합니다. `invite.from`에는 `callerNumber` 또는 기존 `from` 값이 들어오며, 번호 표시 제한이면 `null`입니다.
- 사용자 수락 시 `client.prepareAudioSession()`과 `invite.accept()`를 호출합니다. 시스템 통화 오디오 활성화·비활성화 시 `audioSessionDidActivate()`와 `audioSessionDidDeactivate()`를 연결합니다. 거절은 `invite.reject()`, 통화 종료는 `call.hangup()`입니다.
- `inviteDidEnd`와 `callDidChange`의 `Call.State.Ended`에서 해당 UUID의 시스템 통화와 알림을 닫습니다. `CallerCancelled`에는 벨 시간 만료에 따른 SIP CANCEL도 들어올 수 있습니다.
- 기기 자격, 푸시 토큰, ICE 자격은 보안 저장소에 보관합니다. 계정 API 키와 Firebase 서비스 계정은 앱 서버에서만 관리합니다. 수신을 해제할 때 `client.unregister()`와 서버의 설치 철회를 모두 처리하세요.

실제 FCM 전달과 백그라운드·종료 상태의 수신은 대상 앱과 실기기에서 확인해야 합니다. 설치 자격으로 지원하는 범위는 070 직접 착신입니다.

## 소스 빌드와 패키지 검증

JDK 17, Android SDK Platform 37, Kotlin 2.4.21과 저장소의 Gradle 래퍼를 사용합니다. 빌드에는 Firebase 설정이 필요하지 않습니다.

```sh
./gradlew :voice:testDebugUnitTest :sample:testDebugUnitTest :sample:assembleDebug :voice:bundleMaven
bash scripts/verify-consumer.sh
```

`build/distributions/KoreaAITel-android-maven-0.2.0.zip`에 SDK와 소스, Maven POM, Gradle 모듈 메타데이터, 체크섬과 라이선스가 생성됩니다. 검증 스크립트는 별도 임시 앱에서 이 ZIP만으로 SDK를 설치하고 컴파일과 런타임 의존성, WebRTC 네이티브 라이브러리를 확인합니다. 위 작업은 원격 저장소에 게시하지 않습니다.

[MIT 라이선스](LICENSE) · [외부 라이브러리 고지](THIRD_PARTY_NOTICES.md)
