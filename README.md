# Kirok (키록)

휴대폰 녹음을 알아서 글로 바꾸고 정리해 주는 오픈소스 Android 앱입니다.
녹음이나 통화가 끝나면 Kirok이 새 파일을 찾아 내가 고른 전사 엔진(이 기기 무료 온디바이스 모델 · Google Gemini · MAI-Transcribe 2.5 · 자동 선택 · PC 로컬 전사)으로 전사하고, 원하면 내 PC의 구독 AI로 요약·마인드맵까지 만듭니다. 이 버전은 개발자에게 아무것도 보내지 않습니다.

> Kirok is an open-source Android app that auto-transcribes your phone's voice and call recordings using your choice of STT engine (free on-device models via `sherpa-onnx`, Google Gemini, MAI-Transcribe 2.5, Gemini+MAI auto mode, or local PC bridge) and, optionally, summarizes them with the AI subscriptions already signed in on your own PC (via `kirok-bridge`). This version sends nothing to the developer. Korean UI only for now.

## 기능

- 자동 감지 — 기기 기본 음성·통화 녹음 폴더에 새 녹음이 생기면 자동으로 전사합니다(설치 이후 녹음만, 1초 미만과 말소리가 없는 10초 미만 녹음은 제외). 다른 폴더도 직접 등록할 수 있습니다.
- 멀티 전사 엔진 선택 — 용도와 예산에 따라 원하는 전사 엔진을 자유롭게 골라 씁니다.
  - 이 기기에서 전사(무료, 온디바이스): API 키와 인터넷 없이 기기에서 모델을 내려받아 전사합니다(한국어: SenseVoice, Whisper Tiny, Whisper Large v3 Turbo, Nemotron 3.5, 용량이 작은 TinyASR / 영어 전용: Parakeet 묶음). 상류 릴리스에서 SHA-256·크기를 검증해 내려받으며 앱에는 포함하지 않습니다. 전사 모델 선택 화면에서 용량·예상 시간·라이선스를 확인하고 느린 모델은 충전 중 실행 설정을 켤 수 있습니다. 화자 분리(베타)와 화자 수 지정(자동/2~6명)을 지원합니다. 다른 엔진으로 전사했는데 화자가 없으면, 화자 분리 모델을 받아 둔 경우 전사 뒤에 이 기기에서 화자를 나누며, 사람 수(2~8명)를 정해 다시 나눌 수 있습니다. SenseVoice는 별도 모델 라이선스(FunASR Model Open Source License Agreement v1.1)를 따르므로 GitHub 판에서만 제공하고 Google Play 판에서는 숨깁니다(Play 판 기본 모델은 Nemotron 3.5).
  - 클라우드 API (본인 키): Google Gemini · MAI-Transcribe 2.5(OpenRouter/Azure) · Gemini + MAI 자동 선택 모드를 지원하며 화자 분리·단어 타임스탬프가 있는 전사문을 만듭니다(문장을 누르면 해당 위치부터 재생).
  - PC 로컬 전사 (선택): `kirok-bridge`를 통해 PC의 로컬 전사 백엔드(Cohere Transcribe 2.0 Nano 등)로 전사할 수도 있습니다.
- 요약·마인드맵·AI 질문 (PC 브리지 연결 시) — 통화·회의·강의·메모 템플릿, 내 템플릿, 여러 녹음에 한꺼번에 질문. API 비용 0원 모드 프리셋으로 전사는 이 기기, 요약은 PC 구독으로 맞추고 준비 체크리스트(모델·PC 연결·CLI 로그인)를 볼 수 있습니다.
- 직접 작성과 AI 요약 구분 — 요약 탭에서 내 메모·표시를 "직접 작성"으로 묶어 접고 펼치며, 50개를 넘으면 요약에 반영된 개수를 안내합니다. 플레이어 바의 표시 버튼으로 중요한 순간을 모아 보고 이전/다음으로 이동하며, 할 일의 더보기에서 캘린더 일정 초안을 열 수 있습니다. 요약에 일정이 있으면 "캘린더에 추가"로 캘린더 앱의 새 일정 화면을 엽니다(PC 브리지 0.8.0부터). 녹음 화면에는 최근 순간 칩이 표시됩니다.
- PC 자동 저장 — PC 브리지가 요약을 Markdown 폴더·Notion 등 PC 설정에서 켠 곳에 자동 저장합니다. 통화 녹음은 기본 제외되며 PC 설정에서 싱크별 `include_call: true`를 명시한 대상에만 저장됩니다. 녹음별 "PC 자동 저장 제외" 토글과 "PC에 다시 저장"·여러 녹음 일괄 저장이 있습니다. 시간당 요약 호출 상한(`summary.max_jobs_per_hour`, 기본 30)으로 구독 CLI 반복 호출을 제한하며, 초과 시 대기 후 재개합니다. Notion 토큰은 PC 환경변수 `KIROK_NOTION_TOKEN`으로만 읽습니다. PC 설정에서 직접 연결한 외부 도구로 요약이 저장될 수 있고, 그 도구가 내용을 외부 AI 서비스로 보낼 수 있습니다.
- 요약 후 할 일 (PC 브리지 0.8.0, 기본 꺼짐) — 새 요약의 할 일과 일정을 PC에서 고른 도구 하나에 넘깁니다. Claude·Codex·Antigravity CLI로 초안 파일을 만들거나, 웹훅·내 프로그램·Orca로 보냅니다. PC에서만 고를 수 있고, 통화 녹음과 전사문은 따로 켜야 넘어갑니다. 설정은 `bridge/README.md`에 있습니다.
- PC 웹 뷰어 (PC 브리지 0.9.0 이상, 기본 꺼짐) — PC 브라우저에서 요약과 전사문을 보고 고치며, 할 일을 체크합니다. 고친 내용은 폰에 반영되고, 음성은 보내지 않습니다. 녹음의 일정은 캘린더 파일(.ics)로 받을 수 있습니다(캘린더 파일 받기와 할 일 체크의 폰 반영은 브리지 0.10.0부터).
- 읽기용 파일 — 앱 없이 읽는 .md와 HTML 파일을 백업할 때 함께 저장하거나 zip으로 만듭니다. 암호화되지 않습니다.
- 앱 안 녹음 · 공유로 가져오기 · 기기 녹음 찾아보기 — 빠른 설정의 "녹음" 타일로 바로 녹음을 시작하고 멈출 수 있습니다. 권한을 주지 않아도 직접 녹음하거나 다른 앱에서 공유한 파일은 전사됩니다. 재생 중에는 시스템 미디어 플레이어 알림과 앱 하단 미니 플레이어로 제어할 수 있습니다.
- 화자 음성 지문 (기본 꺼짐) — 기기 안에서만 화자 음성 임베딩을 계산해 이름을 자동 제안·기억합니다(로컬 ONNX Runtime, 모델은 켤 때 1회 내려받아 SHA-256 검증, 오프라인 처리). 동의 화면에서 "켜기"를 눌러야 켜집니다. 전사문에서 화자 이름을 바꾸면 그 목소리를 기억하며, 2인 통화 1-탭 등록과 다른 사람 목소리 직접 등록을 지원합니다. 마이크로 녹음한 파일에서 확실하게 일치한 목소리만 자동으로 보강하고 통화 녹음은 자동 보강하지 않습니다. 음성 지문과 프로필은 전사·요약 서버로 전송하지 않으며 설정에서 기능을 끄면 기기에서 모두 지워집니다.
- 비용 관리 — 월 예산 상한, 셀룰러 한도, Wi‑Fi에서만 전사·요약 옵션.
- 휴지통 — 지운 녹음은 30일 동안 남아 복원할 수 있고, 지금 영구 삭제할 수도 있습니다. 폰과 PC 웹 보관함이 같이 씁니다.
- 내보내기 — Markdown, PDF, SRT 자막.
- 백업·복원 (기본 꺼짐) — 내 PC 브리지로 자동 백업하거나 `.kirokbackup` 파일(암호 선택)로 저장하고, 새 기기·재설치 후 복원합니다. 복원한 녹음은 다시 과금되지 않습니다. 화자 음성 프로필은 암호를 쓰는 수동 백업 파일에 기본 포함(암호가 없으면 직접 체크해야 포함), PC 자동 백업은 별도 설정을 켠 경우에만 포함됩니다.
- Google Drive 백업·복원 (선택·기본 꺼짐) — Google 계정을 연결하면 내 Google Drive의 `Kirok 백업` 폴더로 자동 백업하고 새 기기·재설치 후 복원합니다. 앱이 만든 파일만 접근하는 `drive.file` 권한만 쓰며 API 키와 PC 연결 정보는 가지 않습니다. 암호는 기본 제안(확인 후 건너뛰기 가능), 원본 오디오는 Wi‑Fi에서만 올립니다. Google Play 서비스가 없는 기기에서는 파일 백업을 사용합니다.
- 개인정보 — 녹음·전사문·요약·화자 음성 지문은 휴대폰에만 저장, API 키는 Android Keystore로 암호화(PC 브리지 실행 중 일부 CLI 임시 파일은 종료 즉시 삭제). 자세한 내용은 [개인정보처리방침](PRIVACY_POLICY.md).

## 동작 구조

```
 휴대폰 (Kirok)                                    개발자에게 가는 것: 없음
 ├─ 녹음 오디오 ──(선택 1)──▶ 이 기기의 온디바이스 전사 (무료, 오디오가 기기를 떠나지 않음)
 ├─ 녹음 오디오 ──(선택 2)──▶ 클라우드 STT API (본인 키: Gemini · MAI-Transcribe 2.5 · 자동 선택)
 ├─ 녹음 오디오 ──(선택 3)──▶ 내 PC의 kirok-bridge 로컬 전사 (Cohere Transcribe 2.0 Nano 등, 선택)
 └─ 전사 텍스트 ──HTTPS───▶ 내 PC의 kirok-bridge    (선택, Tailscale 개인 네트워크)
                               ├─▶ PC에 로그인된 내 구독 AI CLI로 요약
                               ├─▶ PC 자동 저장: Markdown · Notion 등 (PC에서 켠 경우만; 통화는 명시한 대상만)
                               ├─▶ 요약 후 할 일: 고른 도구 하나 (PC에서 켠 경우만)
                               ├─▶ 웹 보관함: 브라우저로 보기 (선택, 켠 경우만)
                               └─▶ PC 백업 폴더와 읽기용 파일 (선택, 백업을 켠 경우만)
 ├─ 백업 파일(.kirokbackup) ──▶ 내가 고른 폴더·클라우드 앱 (선택, 암호 권장)
 └─ Google Drive 백업(선택) ──▶ 내 Google Drive의 'Kirok 백업' 폴더 (사용자가 연결·켠 경우만)
```

## 요구 사항

- Android 13 이상 휴대폰 (온디바이스 무료 전사를 쓰면 API 키 불필요)
- 클라우드 전사를 쓰려면(선택): 본인 Gemini API 키(Google AI Studio) 또는 MAI-Transcribe 2.5 API 키(OpenRouter/Azure)
- 요약을 쓰려면(선택): PC 1대 + [Tailscale](https://tailscale.com) + 구독 로그인된 AI CLI 1개 이상(`claude`, `codex`, `agy` 중)

## 비용

Kirok 자체는 무료입니다. 전사는 이 기기에서 무료(온디바이스)로 하거나, 클라우드 엔진을 고르면 본인 Gemini/MAI 요금이 청구됩니다(월 예산 상한 설정 가능). 요약은 PC에 로그인된 본인 구독을 쓰므로 추가 API 요금이 없습니다. PC에 설치된 공식 CLI를 그대로 실행하며 로그인 정보에 접근하지 않습니다. 각 서비스 약관과 사용량 한도는 사용자 계정에 적용됩니다.

## 구성

| 경로 | 내용 |
|---|---|
| [`android/`](android/) | Kotlin + Jetpack Compose 앱 (minSdk 33, targetSdk 36) |
| [`bridge/`](bridge/) | `kirok-bridge` — PC에서 전사문을 받아 로그인된 AI CLI(`claude`, `codex`, `agy`)로 요약하는 Go 단일 바이너리 |
| [`relay/`](relay/) | 준비 중이며 아직 쓰지 않습니다 |

## 설치

1. [Releases](https://github.com/minchopa/kirok/releases)에서 APK를 받아 설치합니다(Google Play 출시 예정).
2. 요약까지 쓰려면 같은 Releases에서 PC용 `kirok-bridge`를 받습니다(Linux·macOS·Windows, amd64·arm64).

직접 빌드하려면 [`android/README.md`](android/README.md)와 [`bridge/README.md`](bridge/README.md)를 참고하세요.

> GitHub Releases의 APK와 Google Play 버전은 서명 키가 달라 서로 덮어 설치되지 않습니다. 바꾸려면 기존 앱을 지운 뒤 설치하세요(앱 데이터는 기기 백업에서 제외되어 옮겨지지 않으므로, 먼저 설정 > 백업으로 백업한 뒤 새로 설치해 복원하세요). 서명이 다른 두 빌드 사이를 옮기는 방법도 이것입니다.

## 빌드

```sh
cd android && ./gradlew testDebugUnitTest assembleDebug     # JDK 17+, Android SDK platform 36
cd bridge  && go test ./... && go build -o bin/kirok-bridge ./cmd/bridge
```

Google Drive 백업을 직접 빌드한 앱에서 쓰려면 본인 Google Cloud 프로젝트에서 Google Drive API를 켜고, Android OAuth 클라이언트를 앱 패키지 이름 + 본인 서명 인증서의 SHA-1(디버그/릴리스 각각)로 등록해야 합니다. 앱에는 클라이언트 ID·시크릿이 들어가지 않습니다. Google Cloud Console 설정 절차는 [`android/README.md`](android/README.md#google-drive-백업을-직접-빌드할-때)를 참고하세요.

## 처음 시작하기

앱을 처음 열면 4단계 안내가 나옵니다. 동의와 전사 방식 선택만 마치면 나머지는 건너뛰어도 홈의 시작 체크리스트에서 이어서 할 수 있습니다.

1. 데이터 전송 동의 — 녹음 오디오는 선택한 클라우드 전사 엔진(기본 Gemini)으로만, 온디바이스를 고르면 이 기기 밖으로 나가지 않습니다. 전사 텍스트는 정리를 위해 본인 PC 브리지(연결 시)로만 전송됩니다.
2. 오디오·알림 권한 — `나중에 허용`을 눌러도 앱을 쓸 수 있습니다.
3. 전사 엔진 및 API 키 — 무료 온디바이스 모델을 고르거나 아래 튜토리얼대로 API 키를 입력합니다.
4. PC 연결 (선택) — `나중에 연결하기`를 누르면 전사만 먼저 써 볼 수 있습니다.

### 튜토리얼 1 · Gemini API 키 발급 (2분)

1. 앱의 `Google AI Studio 열기` 버튼을 누르거나 브라우저에서 <https://aistudio.google.com/apikey> 를 엽니다. Google 계정으로 로그인합니다.
2. API 키 만들기(Create API key)를 누릅니다.
3. 만들어진 키 옆 복사를 누르고 Kirok으로 돌아와 `붙여넣기` → `저장하고 계속`.

권장 설정:
- 유료 등급(결제 사용) 키를 쓰세요. 무료 등급은 입력 데이터가 Google 제품 개선에 쓰일 수 있습니다.
- Google Cloud 콘솔에서 키를 Generative Language API 전용으로 제한하고, Kirok의 설정 > 전사 > 월간 전사 예산을 정해 두세요.

### 튜토리얼 2 · PC 브리지 실행 (`kirok-bridge`)

브리지는 휴대폰이 보낸 전사 텍스트를 PC에 로그인된 구독 AI CLI로 요약합니다. API 키 과금 없이 구독으로만 실행되도록 자식 프로세스에서 API 키 환경변수를 지웁니다. PC에 설치된 공식 CLI를 그대로 실행하며 로그인 정보 파일을 읽거나 복사하지 않습니다. 각 서비스 약관과 사용량 한도는 사용자 계정에 적용됩니다.

```sh
# 사용할 AI CLI 하나 이상에 구독 계정으로 로그인 (예: claude → /login, codex login)
kirok-bridge health          # 설치·로그인 상태 확인
```

서버는 튜토리얼 3에서 페어링한 뒤에 시작합니다. 페어링 전에는 연결 토큰이 없어 `kirok-bridge serve`가 바로 끝납니다.

설치·자동 시작·설정 파일은 [`bridge/README.md`](bridge/README.md)를 보세요.

### 튜토리얼 3 · Tailscale로 휴대폰과 PC 연결

[Tailscale](https://tailscale.com)은 내 휴대폰과 내 PC만 잇는 개인 네트워크입니다. PC를 인터넷에 공개하지 않습니다.

1. PC와 휴대폰에 Tailscale을 설치하고 같은 계정으로 로그인합니다.
2. Tailscale 관리 콘솔에서 MagicDNS와 HTTPS 인증서를 켭니다.
3. PC에서 브리지를 tailnet 안에만 HTTPS로 노출합니다(Funnel은 쓰지 마세요):
   ```sh
   tailscale serve --bg 8787
   ```
4. PC에서 페어링 QR을 띄웁니다:
   ```sh
   kirok-bridge pair            # https://<내-pc>.<tailnet>.ts.net 주소를 자동 감지
   ```
5. 서버를 시작하고 켜 둡니다(기본 127.0.0.1:8787에만 바인드):
   ```sh
   kirok-bridge serve
   ```
6. Kirok의 설정 > PC 브리지 > QR 스캔(또는 온보딩의 `지금 연결하기`)으로 스캔하고 `연결 테스트`를 누릅니다.

휴대폰의 Tailscale 앱도 배터리 사용을 제한 없음으로 두면 요약이 끊기지 않습니다.

### 튜토리얼 4 · PC 브라우저에서 보기

1. 앱의 설정 > PC 브리지에서 PC 웹 뷰어를 켭니다.
2. PC에서 `kirok-bridge web`을 실행하고, 나온 주소를 브라우저에서 엽니다. 앱의 로그인 코드로도 들어갈 수 있습니다.

## 자주 묻는 질문

- 녹음이 자동으로 안 잡혀요. 오디오 권한을 허용했는지, 녹음 앱이 다른 폴더에 저장하지 않는지 확인하고 설정 > 감지 폴더에서 폴더를 직접 선택하세요. 일부 기기는 절전 정책 때문에 배터리 제한 없음 설정이 필요합니다(시작 체크리스트 참고).
- PC가 꺼져 있으면? 전사는 계속되고, 요약은 PC가 다시 연결되면 자동으로 이어집니다.
- 휴대폰을 바꾸려면? ① 이전 폰에서 설정 > 백업으로 PC 백업·Google Drive 백업을 켜거나 백업 파일을 만듭니다 ② 새 폰에 Kirok 설치 → 동의·권한 → PC 브리지 페어링(또는 Google Drive 연결) ③ 시작 화면의 "이전 기록 가져오기"(또는 설정의 복원)에서 복원 ④ API 키를 다시 입력합니다. PC에서 복원할 때 "이 백업을 이어서 사용"을 켜 두면 새 폰이 같은 백업을 이어 씁니다.
- API 키는 왜 복원되지 않나요? 키와 PC 연결 토큰은 보안을 위해 어떤 백업에도 넣지 않습니다. 새 기기에서 다시 입력·페어링하세요.
- 오디오 없이 복원하면? 전사문·요약·메모는 모두 보이고 검색·질문도 됩니다. 재생은 "원본 오디오 없음"으로 표시되며, 같은 파일이 휴대폰에 있으면 자동으로 다시 연결되고, 아니면 상세 화면의 "파일 연결" 또는 "백업에서 받기"로 연결합니다. 복원한 녹음은 자동으로 전사·요약하지 않습니다.

## 통화 녹음 관련 주의

Kirok은 통화를 직접 녹음하지 않고, 기기 기본 전화 앱이 만든 녹음 파일만 읽습니다. 통화·회의 녹음에는 다른 사람의 음성이 들어 있으므로 녹음과 그 처리(외부 API 전송 포함)가 거주 지역 법령에 맞는지, 상대방의 동의가 필요한지 직접 확인하세요.

## 비제휴 고지

Kirok은 독립 오픈소스 프로젝트이며 Google LLC, Samsung Electronics 및 그 계열사와 제휴하거나 후원·승인을 받지 않았습니다. 삼성 음성 녹음·통화 녹음 파일 형식을 인식하는 것은 호환성 기능일 뿐입니다. Google, Gemini, Google AI Studio, Samsung, Galaxy, Tailscale, Claude, Codex는 각 소유자의 상표입니다. 각 AI 서비스는 해당 약관 범위 안에서 본인 계정으로만 사용하세요. 앱에 포함된 Google Play 서비스 구성요소(QR 코드 스캐너, ML Kit 글자 인식)에는 Google의 약관이 따로 적용됩니다.

## 라이선스

[MIT](LICENSE) © 2026 Kirok Contributors

### 서드파티 고지

앱은 온디바이스 전사·화자 분리·로컬 음성 지문 추론에 sherpa-onnx(Apache-2.0)와 그 안에 정적 링크된 ONNX Runtime(MIT, Microsoft Corporation)을 포함하며, 후보 모델 정보는 아래 라이선스를 따릅니다. 모델 파일은 앱에 포함되지 않고 사용자가 기능을 켤 때 별도로 내려받습니다.

- sherpa-onnx 2.0.4 (앱이 쓰지 않는 기능을 빼고 직접 빌드, 방법은 [`android/sherpa`](android/sherpa/README.md)) — Apache-2.0
- ONNX Runtime (sherpa-onnx AAR에 정적 링크) — MIT
- 3D-Speaker CAM++ zh-cn 16k common (`iic/speech_campplus_sv_zh-cn_16k-common`) — Apache-2.0
- 3D-Speaker ERes2Net-Base 200k zh-cn 16k common — Apache-2.0
- WeSpeaker VoxCeleb ResNet34-LM (`Wespeaker/wespeaker-voxceleb-resnet34-LM`) — CC BY 4.0

전체 저작권·라이선스 고지는 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)를 참고하세요.
