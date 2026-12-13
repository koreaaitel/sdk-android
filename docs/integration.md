# 앱 서버에서 070 푸시 착신 연결하기

이 가이드는 한국AI통신 음성 SDK 0.1.1 프리뷰용입니다. 앱 서버가 발송 키를 관리하고, 모바일 앱은 자신의 설치에 발급된 수신 자격만 받습니다. 실제 APNs·FCM 전달과 종료 상태에서의 수신은 배포 전 앱의 실기기에서 확인하세요.

## 1. 수신할 번호와 권한 준비

SIP 트렁크 옵션이 있는 계정에서 070 번호의 착신 방식을 `routingType=softphone`으로 설정하고 활성 SIP 자격의 UUID를 `sipCredentialId`에 연결합니다. 부모 자격에 IP 허용 목록이 있으면 모바일 접속도 제한됩니다. 이 프리뷰는 070 번호로 직접 걸려온 전화의 착신을 지원합니다. 그룹 착신, VoiceML, 웹훅 및 발신에는 이 설치 자격을 사용할 수 없습니다.

앱 서버가 로그인 사용자의 번호 접근 권한을 확인하고 계정과 번호, 부모 SIP 자격, 앱별 발송 자격을 직접 선택해야 합니다. 요청에서 받은 ID만으로 번호 접근을 허용하지 마세요.

모든 API는 `https://api.koreaaitel.com/v1/accounts/{accountId}` 아래에 있습니다. 서버에서만 계정 전체 권한 키로 `Authorization: Bearer <API_KEY>`를 설정하고 요청 본문은 `Content-Type: application/json`으로 보냅니다. 앱, 저장소, 진단 로그에 계정 키나 발송 키를 넣지 마세요. 요청·응답 본문은 프록시와 오류 수집기에서도 제외하세요.

## 2. 앱별 발송 자격 등록

`POST /push-credentials`에 해당 플랫폼의 JSON 하나를 전송합니다. 아래 값은 자리표시자입니다. 개인 키는 서버에서 비밀 저장소를 통해 불러와 PKCS#8 PEM 문자열로 JSON 직렬화하세요.

**iOS**는 PushKit을 사용하는 앱의 번들 ID와 해당 앱에 발송할 수 있는 APNs 키(P-256)를 사용합니다. 번들 ID에 `.voip`는 붙이지 않습니다.

```json
{
  "provider": "apns",
  "teamId": "<Apple Team ID>",
  "keyId": "<Apple Key ID>",
  "bundleId": "com.example.calls",
  "privateKey": "<APNs signing key>"
}
```

**Android**는 앱의 Firebase 프로젝트에서 메시지 전송 권한이 있는 서비스 계정의 키(RSA 2048비트 이상)를 사용합니다. 클라이언트 설정 파일과 서버용 개인 키는 용도가 다릅니다.

```json
{
  "provider": "fcm",
  "projectId": "example-calls",
  "clientEmail": "push@example-calls.iam.gserviceaccount.com",
  "privateKey": "<FCM service account signing key>"
}
```

응답이 `201`이면 `id`를 보관합니다. `409 push_credential_exists`이면 `GET /push-credentials`의 `data` 목록에서 `provider`와 `pnParam`을 확인해 등록된 ID를 찾습니다. 등록 성공은 발송 권한이나 실제 푸시 도착을 보장하지 않습니다.

## 3. 설치별 수신 자격 발급

앱에서 설치마다 UUID를 한 번 만들어 보관합니다. 서버에서 사용자와 설치 UUID의 연결을 확인하고 아래 경로에 요청합니다. `credentialId`는 1단계의 부모 SIP 자격 UUID입니다.

```http
PUT /v1/accounts/{accountId}/sip-credentials/{credentialId}/devices/{installationId}
Content-Type: application/json

{
  "number": "<070 number>",
  "pushCredentialId": "<id from step 2>",
  "appEnv": "production"
}
```

- 번호는 하이픈 없는 국내 형식 또는 E.164 형식으로 입력합니다. APNs 개발 샌드박스는 `development`, 배포용 APNs와 모든 FCM은 `production`입니다.
- `200` 응답의 `{number, sip, push}` JSON 전체를 인증된 해당 설치에만 HTTPS로 전달합니다. `sip`에는 `aor`, `username`, `password`, `realm`, `wsUrl`이 있고 `push`에는 `provider`, `param`이 있습니다. 비밀번호는 이 응답에서만 제공됩니다. 캐시를 끄고 단말의 보안 저장소에 보관합니다.
- 공개 서비스의 `sip.wsUrl`은 `wss://sip.koreaaitel.com:5063`입니다. `sip.realm`은 계정 ID를 소문자로 바꾼 `<account>.sip.koreaaitel.com`이고 `sip.aor`는 `<username>@<realm>`입니다. 앱은 발급 응답을 그대로 사용합니다. 주소만 바꾸면 SIP 인증에 실패합니다.
- **이전 프리뷰에서 업그레이드할 때** 앱의 SDK와 허용 주소를 먼저 업데이트합니다. 기존 설치 UUID로 서버에서 한 번만 재발급하고 앱에 저장한 응답 전체를 교체한 뒤 다시 등록합니다.
- 같은 설치에 다시 PUT하면 비밀번호가 교체됩니다. 앱 실행 때마다 호출하지 마세요. 재발급은 한 번에 한 건씩 처리하고 이전 응답을 폐기합니다. 같은 자격을 웹 브라우저나 다른 SIP 클라이언트에 복사하지 마세요.
- `403`이면 계정 범위와 SIP 트렁크 옵션을, `404`이면 번호와 부모 자격의 연결 및 발송 자격을 확인합니다. `409 device_conflict`이면 기존 설치를 먼저 해제합니다. `409 device_limit`이면 사용하지 않는 설치를 해제합니다. 번호당 모바일 설치 한도는 기존 앱과 합쳐 5대입니다.

## 4. 모바일 앱에서 받기

샘플 앱의 등록 코드를 참고하세요. 서버가 전달한 WSS 주소와 앱 식별자를 확인한 뒤 PushKit VoIP 토큰 또는 FCM 등록 토큰을 `push.param`과 함께 SDK에 등록합니다. 토큰이 바뀌면 등록을 갱신합니다. `pushSupported`가 참인지 확인하세요. 기기 발급 응답에는 ICE 서버 목록이 없습니다. 별도 STUN/TURN 서버가 필요하면 SDK 초기화 시 설정합니다.

착신 푸시의 `line`과 설치 번호를 대조하고 `callUuid`로 통화를 구분합니다. 같은 통화를 중복 표시하지 마세요. 푸시가 도착하면 SDK에 전달해 SIP 등록을 갱신합니다. 사용자가 받을 때 `accept()`를 호출하면 SDK가 SIP 초대가 도착할 때까지 기다립니다. 발신자 취소, 다른 단말 응답, 만료 시에는 시스템 통화 화면도 닫습니다. 추가로 연결된 브라우저가 먼저 응답할 수도 있습니다.

출시 전에는 앱이 백그라운드에 있을 때의 푸시 수신, 수락 전 취소, 미응답, 수락 후 양방향 음성, 로그아웃 뒤 수신 중단을 확인하세요. 푸시나 SIP 등록 성공만으로 발신자가 들은 연결음이나 실제 통화료를 판정할 수 없습니다.

## 5. 로그아웃과 키 교체

로그아웃할 때 SDK 등록을 해제하고 서버에서 `DELETE /sip-credentials/{credentialId}/devices/{installationId}`를 호출한 뒤 기기 자격을 지웁니다. 번호, 앱이나 환경을 바꾸는 경우에도 기존 설치를 해제한 후 다시 발급합니다.

**앱 발송 키를 삭제하면 해당 키에 연결된 모든 설치가 해제됩니다.** 키를 교체할 때만 영향 범위를 확인하고 `DELETE /push-credentials/{pushCredentialId}`를 호출한 뒤 2단계부터 다시 진행합니다. 두 삭제 API는 성공 시 `204`를 반환하며 반복할 수 있습니다.
