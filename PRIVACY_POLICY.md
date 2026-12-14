# Kirok 개인정보처리방침

시행일: 2026-12-14 · 적용 대상: Android 앱 **Kirok (키록)** (`io.github.stopthinkingman.kirok`) 및 PC용 `kirok-bridge`

Kirok은 휴대폰의 녹음을 글로 바꾸고(전사) 정리(요약·마인드맵)하는 오픈소스 앱입니다. **Kirok에는 개발자가 운영하는 서버가 없습니다.** 개발자는 사용자의 녹음, 전사문, 요약, 연락처, 위치, 기기 식별자 등 어떠한 개인정보도 수집·보관·열람하지 않으며, 제3자에게 판매하거나 광고 목적으로 공유하지 않습니다.

## 1. 데이터가 이동하는 경로

| 데이터 | 어디로 | 왜 | 누구의 계정으로 |
|---|---|---|---|
| 녹음 오디오 + 전사 힌트 단어(용어집 용어, 파일명에서 읽은 통화 상대 이름) | 사용자가 선택한 전사 엔진: **Google Gemini API** (기본) · **OpenRouter / Microsoft Azure Foundry** (`MAI-Transcribe 2.5` 선택 시) · **본인 PC의 `kirok-bridge`** (로컬 전사 선택 시) | 전사(음성 → 글) | **사용자 본인**이 발급해 입력한 API 키 또는 본인 PC |
| 전사 텍스트와 부속 정보: 제목 힌트, 폴더 유형, 길이, 녹음 시각, 화자 이름, 사용자가 쓴 메모와 사진에서 인식한 글자, 용어집, 사용자 템플릿 지시문, AI 질문과 이전 대화, 여러 녹음 질문 시 각 녹음의 제목·시각·요약 | 사용자가 직접 연결한 **본인 PC의 `kirok-bridge`** | 요약·마인드맵·정리본·AI 질문 | 사용자 PC에 로그인된 사용자 본인의 AI 구독 |
| 원본 녹음, 전사문, 요약, 메모, 사진 원본, API 키, 브리지 주소·토큰, 설정 | **이 휴대폰에** 저장 (사진 원본은 어디로도 전송하지 않음) | 앱 사용 | — |

- 오디오는 HTTPS로 Google에 전송되며, 전사가 끝나면 앱이 업로드한 원격 파일의 삭제를 즉시 요청합니다. Google이 데이터를 처리하는 방식은 [Gemini API 추가 약관](https://ai.google.dev/gemini-api/terms)과 [Google 개인정보처리방침](https://policies.google.com/privacy)을 따릅니다. **Gemini 무료 등급은 입력 데이터가 Google 제품 개선에 사용될 수 있으므로 유료 등급 키 사용을 권장합니다.**
- PC 브리지를 연결하지 않으면 전사 텍스트와 위 부속 정보는 휴대폰 밖으로 나가지 않습니다. 브리지는 완료된 요약을 영구 저장하지 않고 메모리에만 잠시(최대 24시간, 최대 500건, 중복 요청 방지용) 보관합니다. 단, 요약 실행 중 `codex` CLI는 출력 전달을 위해 실행별 임시 디렉터리(가능하면 `$XDG_RUNTIME_DIR` 메모리 기반 tmpfs, 없으면 OS 임시 경로)에 임시 파일을 생성하고 실행 종료 직후 삭제하며, `agy` CLI는 로컬 세션 생성 후 즉시 정리를 호출합니다(프로세스 강제 종료 등 비정상 종료 시 임시 파일·세션이 일시적으로 남을 수 있습니다). 브리지가 호출하는 AI CLI(예: Claude, Codex, Antigravity)의 데이터 처리는 각 서비스의 약관을 따릅니다.
- 휴대폰과 PC 사이 연결은 HTTPS만 허용합니다(예: Tailscale의 개인 네트워크). 평문 HTTP는 차단됩니다.

## 2. 기기 안에서만 동작하는 Google Play 서비스 구성요소

- **QR 코드 스캐너**(Google Code Scanner): PC 브리지 페어링 QR을 읽을 때만 사용합니다. 앱은 카메라 권한을 요청하지 않습니다.
- **글자 인식**(ML Kit Text Recognition): 녹음에 첨부한 사진의 글자를 기기 안에서 읽습니다.
- 이 구성요소들은 Google Play 서비스가 제공하며, Google이 서비스 운영을 위해 수집할 수 있는 정보는 Google의 정책을 따릅니다. 개발자는 그 정보에 접근하지 않습니다.

## 3. 권한과 사용 목적

| 권한 | 목적 | 거부 시 |
|---|---|---|
| 오디오 파일 접근 (`READ_MEDIA_AUDIO`) | 기기 기본 음성·통화 녹음 폴더의 새 녹음 자동 감지 | 자동 감지만 꺼지고, 앱 안 녹음과 공유로 가져오기는 동작 |
| 알림 (`POST_NOTIFICATIONS`) | 전사·요약 완료 및 진행 알림 | 알림 없이 동작 |
| 마이크 (`RECORD_AUDIO`) | 앱 안에서 직접 녹음할 때만 | 앱 안 녹음만 불가 |
| 인터넷·네트워크 상태 | Gemini API·PC 브리지 통신, Wi‑Fi 전용 설정 확인 | — |
| 포그라운드 서비스 (데이터 동기화·마이크) | 업로드·전사 진행 중, 앱 안 녹음 중에만 | — |

모든 파일 접근(`MANAGE_EXTERNAL_STORAGE`), 연락처, 위치, 전화 상태 권한은 요청하지 않습니다.

## 4. 보관과 삭제

- API 키와 PC 브리지 토큰은 Android Keystore로 암호화해 기기에만 저장합니다.
- 기기 백업·기기 간 이전에서 앱 데이터는 제외됩니다.
- 앱에서 녹음을 삭제하면 전사문·요약·사본이 함께 삭제됩니다(기기 원본 녹음 파일은 그대로 둡니다). 앱을 삭제하면 모든 앱 데이터가 지워집니다.
- 데이터 전송 동의는 **설정 > 개인정보 > 데이터 전송 동의 철회**에서 언제든 철회할 수 있으며, 철회하면 자동 감지와 전송이 중단됩니다.

## 5. 통화 녹음

통화 녹음에는 상대방의 음성이 포함됩니다. 녹음과 그 처리가 관련 법령에 맞는지, 상대방의 동의가 필요한지는 사용자가 확인해야 합니다.

## 6. 아동

Kirok은 만 14세 미만 아동을 대상으로 하지 않습니다.

## 7. 비제휴 고지

Kirok은 독립 오픈소스 프로젝트이며 **Google LLC, Samsung Electronics 및 그 계열사와 제휴하거나 그들로부터 후원·승인을 받지 않았습니다.** Google, Gemini, Google AI Studio, Samsung, Galaxy는 각 소유자의 상표입니다.

## 8. 변경과 문의

이 방침이 바뀌면 이 문서와 앱 저장소의 변경 이력에 게시합니다. 문의는 프로젝트 GitHub 저장소의 Issues로 남겨 주세요: <https://github.com/Stopthinkingman/kirok/issues>

---

## English summary

- **No developer server.** The Kirok developers do not collect, store, view, sell or share any personal data.
- **Audio** (plus hint words: glossary terms and caller names read from file names) is sent over HTTPS only to the transcription engine chosen by the user (**Google Gemini API** by default, **OpenRouter / Microsoft Azure Foundry** if MAI-Transcribe 2.5 is selected, or the **user's own PC bridge** if local transcription is selected), using the user's own API key or PC. For Gemini, uploaded files are deleted right after. Each provider's terms apply.
- **Transcript text** and related context (title hint, length, time, speaker names, the user's notes and text recognized from attached photos, glossary, custom template instructions, Ask questions) are sent only to the **user's own PC bridge (`kirok-bridge`)** if the user pairs one. Photos themselves never leave the device. The bridge does not persist transcripts or summaries permanently (in-memory cache up to 24h / 500 entries); during execution, `codex` writes a temporary output file in a per-run temp directory (deleted immediately on exit) and `agy` cleans up its local session right after completion (abnormal termination may leave temporary artifacts until cleaned).
- Recordings, transcripts and summaries stay **on the device**. Keys are encrypted with the Android Keystore; app data is excluded from backups.
- On-device Google Play services components (Code Scanner for pairing QR, ML Kit text recognition) are used; the app requests no camera, contacts or location permission.
- Permissions can be refused; the app stays usable (in-app recording and share import keep working).
- Kirok is **not affiliated with, endorsed or sponsored by Google or Samsung**.
- Contact: GitHub Issues at <https://github.com/Stopthinkingman/kirok/issues>.
