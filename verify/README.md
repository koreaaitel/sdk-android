# KoreaAITel Verify · Android 0.2.0 프리뷰

010 번호를 등록하고 전화를 거는 방법은 [010 번호로 전화 걸기](../docs/caller-number-calls.md)를 참고하세요. 아래는 문자를 보내 번호와 기기를 확인하는 기본 인증입니다.

Android 8.0(API 26) 이상에서 발신 문자와 Android Keystore 설치 키의 서명을 확인합니다. 서버 활성화가 필요한 출시 전 버전입니다. 명의자 확인(CI), 현재 SIM의 번호, 같은 기기에서 문자 발송, 하드웨어 키 보관을 보장하지 않습니다. 전화 발신이나 발신번호 표시 권한을 부여하지 않습니다.

## 독립 설치

저장소 루트에서 JDK 17과 Android SDK 37을 사용합니다.

```sh
./gradlew :verify:publishReleasePublicationToBundleRepository
bash scripts/verify-android-consumer.sh
```

첫 명령으로 생성된 `verify/build/repository` 디렉터리를 고객 앱의 `vendor/koreaaitel-maven`에 복사합니다. 두 번째 명령은 임시 프로젝트에 동일한 방식으로 설치하여 [샘플 앱](../verify-sample/src/main/java/com/koreaaitel/verifysample/MainActivity.kt)을 빌드합니다. 원격 Maven 저장소에는 게시하지 않습니다.

```kotlin
// settings.gradle.kts의 dependencyResolutionManagement.repositories
maven { url = uri("vendor/koreaaitel-maven") }

// 앱 build.gradle.kts의 dependencies
implementation("com.koreaaitel:verify:0.2.0")
```

## 앱에서 사용하기

고객사 서버의 고정 HTTPS 주소와 로그인한 사용자별로 유지하는 불투명 식별자를 사용합니다. 앱에 계정 API 키를 넣지 않습니다. 로그아웃 시 요청을 취소하고 클라이언트를 폐기합니다. 로그인 사용자가 바뀌면 새 클라이언트를 만듭니다.

```kotlin
import com.koreaaitel.verify.KoreaAITelVerify

// 로그인한 사용자별 ViewModel에서 생성합니다.
val client = KoreaAITelVerify(context, backendUrl, userScope) { currentUserAccessToken() }

// 사용자가 인증을 시작했을 때 코루틴에서 호출합니다.
val id = client.verifyPhoneNumber(phoneNumber)
activity.startActivity(client.composeIntent(activity))

// 사용자가 문자 전송을 확인하는 버튼을 눌렀을 때 호출합니다.
val result = client.completeVerification()
```

1. `isSupported(context)`는 문자 기능과 기본 문자 앱을 확인합니다. 실제 개통이나 발송 가능 여부는 검증하지 않습니다. 미지원 환경에서는 세션 생성 전에 중지합니다.
2. `verifyPhoneNumber`는 010으로 시작하는 11자리 번호와 설치 키 지문을 고객사 서버로 전달합니다. 같은 생성 요청을 재시도할 때 같은 UUID를 두 번째 인수로 전달합니다. 같은 요청의 중복 응답은 ID만 돌려주므로 `pendingSessionId`로 상태를 조회합니다.
3. 듀얼 SIM 사용자는 문자 앱에서 입력한 번호의 발신 회선을 직접 선택합니다. 선택 UI는 기본 문자 앱에 따라 달라집니다. SDK는 자동 전송하거나 문자를 읽지 않습니다. 발송을 취소했다면 `cancelVerification(id)`를 호출합니다.
4. 문자 앱에서 돌아오는 동작은 인증 증거가 아닙니다. `completeVerification()`은 서버가 대기 중이면 2초 간격으로 확인합니다. 확인을 중단하려면 해당 코루틴을 취소하고 종료를 기다린 뒤 취소 API를 호출합니다. 응답 유실 시 `getVerification(id)`로 조회합니다. 앱이 종료되어 토큰을 잃으면 서버에서 세션 상태를 복원하고 미완료 세션은 취소 후 다시 시작합니다.
5. 등록 후 연결 ID로 `getBinding`, `verifyBinding`, `unbindDevice`를 호출합니다. 재검증은 등록된 키 소유를 확인합니다. 번호 소유를 다시 확인하거나 키를 분실했다면 새 문자 인증이 필요합니다.
6. `VerifyException.reason`을 처리합니다. RATE_LIMITED는 retryAfterSeconds를 참고하고 STOPPED는 재시도를 중단합니다. 사용자에게 표시할 오류는 샘플을 참고하세요.

## 고객사 서버

SDK는 backendUrl 뒤에 다음 경로를 추가합니다. 고객사 서버는 로그인 세션과 소유권을 확인하고 허용된 경로·필드만 계정 인증으로 전달합니다. 앱에서 사용자나 앱 범위를 임의 지정하도록 허용하지 않습니다. HTTP 상태와 JSON 본문, Retry-After를 유지합니다. 번호·토큰·인증 문자·서명을 로그나 캐시에 남기지 않습니다.

| 요청 | 처리 |
| --- | --- |
| POST /v2/verification-sessions | phoneNumber, platform, keyFingerprint, idempotencyKey에 서버가 확정한 appId와 externalUserId를 추가 |
| GET 또는 DELETE /v2/verification-sessions/{id} | 상태 조회 또는 취소 |
| GET 또는 DELETE /v2/device-bindings/{id} | 연결 조회 또는 해제 |
| POST /v2/device-bindings/{id}/challenges | 재검증 난수 발급 |
| POST /v2/device-bindings/{id}/challenges/{challengeId}/verify | challenge와 signature 제출 |

생성 외 요청은 서버가 X-Verify-App-Id와 X-Verify-User-Id를 설정합니다. 새 세션의 sessionToken은 SDK가 한국AI통신 start와 complete에만 사용합니다. 고객사 서버에서 검증 결과를 직접 확인한 후 서비스 접근을 결정합니다.

## 검증

샘플은 기본값에서 로그인 요청을 차단합니다. 실제 인증은 고객사 로그인과 서버 주소를 연결한 후 진행합니다.

```sh
./gradlew :verify:testDebugUnitTest :verify-sample:assembleDebug
./gradlew :verify:connectedDebugAndroidTest
```

기기 테스트는 Keystore 서명과 기본 문자 앱 호출 조건을 확인하며 문자를 전송하지 않습니다. 실제 단말에서 회선 선택, 문자 취소, 올바른 회선과 다른 회선으로 발신한 경우, 서버 수신 후 연결·재검증·해제를 별도로 확인하세요.
