# 010 전화 예제

본인 명의 010 번호를 등록하고 그 번호로 전화를 거는 Android 앱입니다. 고객사 서버 예제도 함께 들어 있습니다. 함수별 설명은 [010 번호로 전화 걸기](../docs/caller-number-calls.md)를 참고하세요.

| 위치 | 역할 |
| --- | --- |
| [PhoneApp.kt](src/main/kotlin/com/koreaaitel/phonesample/PhoneApp.kt) | 등록 결과 보관, 통화 허가, 발신 |
| [RegisterNumber.kt](src/main/kotlin/com/koreaaitel/phonesample/RegisterNumber.kt) | 번호 등록 화면 |
| [MainActivity.kt](src/main/kotlin/com/koreaaitel/phonesample/MainActivity.kt) | 키패드와 통화 화면 |
| [server](server/server.mjs) | 고객사 서버 예제 |

화면은 참고용입니다. 그대로 가져가 고치거나 앱 디자인에 맞게 새로 만들면 됩니다.

## 1. 고객사 서버 실행

`server/.env`를 만들고 값을 채웁니다. 이 파일은 저장소에 올라가지 않습니다.

```
KAT_API_KEY=한국AI통신 API 키
KAT_APP_ID=한국AI통신에 등록한 앱 ID
SAMPLE_LOGIN_TOKEN=직접 만든 긴 임의 문자열
SAMPLE_USER_ID=member-1
```

```sh
node --env-file=server/.env server/server.mjs
```

휴대폰에서 접속하려면 HTTPS 주소가 필요합니다. 개발 중에는 cloudflared로 임시 주소를 열 수 있습니다.

```sh
cloudflared tunnel --url http://127.0.0.1:8787
```

## 2. 앱 설치

`config.example`을 `config.properties`로 복사해 패키지 이름, 서버 주소, 로그인 토큰을 적습니다. 휴대폰을 연결하고 설치합니다.

```sh
./gradlew :phone-sample:installDebug
```

한국AI통신에 등록할 서명 인증서 값은 아래 명령으로 확인합니다.

```sh
apksigner verify --print-certs phone-sample/build/outputs/apk/debug/phone-sample-debug.apk
```

## 3. 전화 걸기

1. 010 번호 등록을 누르고 본인 정보와 문자로 받은 인증번호를 입력합니다.
2. 키패드로 국내 번호를 누르고 전화를 겁니다.
3. 다른 휴대폰에서 등록한 010 번호가 표시되는지, 양쪽 소리가 들리는지 확인합니다.

에뮬레이터에서는 번호 등록 화면까지만 확인할 수 있습니다. 전화는 실제 휴대폰에서만 걸 수 있습니다.
