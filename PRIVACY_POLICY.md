# Kirok 개인정보처리방침

시행일: 2026-12-23 · 적용 대상: Android 앱 **Kirok (키록)** (`io.github.stopthinkingman.kirok`, v0.11.0 기준) 및 PC용 `kirok-bridge`

Kirok은 휴대폰의 녹음을 글로 바꾸고(전사) 정리(요약·마인드맵)하는 오픈소스 앱입니다. **Kirok에는 개발자가 운영하는 서버가 없습니다.** 전사는 Google Gemini·MAI-Transcribe 2.5 같은 클라우드 엔진을 고르거나, 모델을 내려받아 **이 기기 안에서만(온디바이스)** 처리할 수 있습니다. 개발자는 사용자의 녹음, 전사문, 요약, 연락처, 위치, 기기 식별자 등 어떠한 개인정보도 수집·보관·열람하지 않으며, 제3자에게 판매하거나 광고 목적으로 공유하지 않습니다.

## 1. 데이터가 이동하는 경로

| 데이터 | 어디로 | 왜 | 누구의 계정으로 |
|---|---|---|---|
| 녹음 오디오 + 전사 힌트 단어(용어집 용어, 파일명에서 읽은 통화 상대 이름) | 사용자가 선택한 전사 엔진: **Google Gemini API** · **OpenRouter / Microsoft Azure Foundry** (`MAI-Transcribe 2.5` 선택 시) · **본인 PC의 `kirok-bridge`** (PC 로컬 전사 선택 시) · **이 기기(무료, 온디바이스 선택 시 오디오가 기기를 떠나지 않음)** | 전사(음성 → 글) | **사용자 본인**이 발급해 입력한 API 키, 본인 PC 또는 이 기기 |
| 온디바이스 전사 모델 가중치(Google Play 판: Nemotron 3.5 · Whisper Tiny/Large v3 Turbo · Parakeet; GitHub 판은 SenseVoice 포함; 공통 보조 모델: Silero VAD · pyannote segmentation 3.0 · 3D-Speaker CAM++) | 공개 GitHub 릴리스(`k2-fsa/sherpa-onnx` 상류 주소)에서 **사용자가 내려받기를 누를 때만** 이 기기로 내려받아 앱 전용 폴더에 저장(고정 SHA-256·크기 검증). 내려받기 요청에는 개인정보가 없고, 모델 파일은 앱에 포함되지 않습니다 | 무료 온디바이스 전사·화자 분리 | — |
| PC 자동 저장(사용자가 PC 설정에서 켠 경우만): 완료된 요약과 설정에 따라 전사문 | **Markdown 파일**(사용자 PC 폴더) · **사용자가 PC 설정에서 직접 연결한 외부 도구**(그 도구가 내용을 외부 AI 서비스로 보낼 수 있음) · **Notion**(사용자 본인 계정의 워크스페이스로 PC 브리지가 전송) | 요약 결과 보관·검색 | 사용자 본인 PC·계정. 통화 녹음은 기본 제외되며, PC 설정에서 싱크별 `include_call: true`/`calls: true`를 명시한 대상에만 저장됩니다. 녹음별 "PC 자동 저장 제외"를 켜면 어떤 대상에도 저장하지 않습니다 |
| 전사 텍스트와 부속 정보: 제목 힌트, 폴더 유형, 길이, 녹음 시각, 화자 이름, 사용자가 쓴 메모와 사진에서 인식한 글자, 용어집, 사용자 템플릿 지시문, AI 질문과 이전 대화, 여러 녹음 질문 시 각 녹음의 제목·시각·요약 | 사용자가 직접 연결한 **본인 PC의 `kirok-bridge`** | 요약·마인드맵·정리본·AI 질문·AI 보정(추측) | 사용자 PC에 로그인된 사용자 본인의 AI 구독 |
| 원본 녹음, 전사문, 요약, 메모, 사진 원본, API 키, 브리지 주소·토큰, 설정 | **이 휴대폰에** 저장 (사진 원본은 사용자가 백업을 켜고 사진 포함을 선택한 경우에만 백업 위치로 복사됩니다) | 앱 사용 | — |
| 화자 음성 지문(임베딩)·화자 프로필, 기능용 ONNX 모델 | **이 휴대폰에만** 저장 (모델은 사용자가 기능을 켤 때 공개 GitHub 릴리스에서 1회 내려받아 SHA-256 검증) | 화자 자동 식별 | — |
| 백업: 전사·요약·메모·태그·하이라이트·AI 질문·화자 이름·설정, 선택 시 원본 오디오·첨부 사진 (통화 녹음 기록 포함) | **본인 PC의 `kirok-bridge` 백업 폴더** 또는 **사용자가 고른 파일·폴더(클라우드 앱 포함)** | 기기 변경·분실 대비, 새 기기로 옮기기 | 사용자 본인. **기본 꺼짐**, 사용자가 켜거나 직접 만들 때만 |
| 백업(선택): 화자 음성 프로필과 음성 샘플(임베딩) | 위와 같은 백업 위치. 수동 `.kirokbackup`은 내보내기 화면의 "음성 지문 포함" 체크박스가 기본 켜짐, PC 자동 백업은 설정의 "PC 백업에 음성 지문 포함"을 켠 경우에만 포함 | 화자 이름·별칭 복원 | 사용자 본인. 원하지 않으면 체크를 끄거나 PC 설정을 끄면 됩니다 |
| Google Drive 백업(선택, 기본 꺼짐): 전사·요약·메모 등 백업 데이터, 선택 시 원본 오디오·사진·음성 지문 | **사용자 본인의 Google Drive**(`Kirok 백업` 폴더) | 기기 변경·분실 대비, 새 기기로 옮기기 | **사용자 본인 Google 계정**. 기본 꺼짐, 사용자가 직접 연결·켤 때만. 개발자 서버 없음 |

- 오디오는 HTTPS로 Google에 전송되며, 전사가 끝나면 앱이 업로드한 원격 파일의 삭제를 바로 요청하며, 요청이 실패해도 파일은 48시간 뒤 Google에서 만료됩니다. Google이 데이터를 처리하는 방식은 [Gemini API 추가 약관](https://ai.google.dev/gemini-api/terms)과 [Google 개인정보처리방침](https://policies.google.com/privacy)을 따릅니다. **Gemini 무료 등급은 입력 데이터가 Google 제품 개선에 사용될 수 있으므로 유료 등급 키 사용을 권장합니다.**
- **용어집**: 사용자가 직접 넣은 단어만 들어갑니다. 편집 내용(직접 고친 발화·찾아 바꾸기)에서 추천된 단어는 사용자가 **등록**을 누른 경우에만 용어집에 들어가며, 추천 목록과 용어집 기준 "추측 보정"은 이 휴대폰 안에서만 만들어지고 따로 전송되지 않습니다.
- PC 브리지를 연결하지 않으면 전사 텍스트와 위 부속 정보는 휴대폰 밖으로 나가지 않습니다. 브리지는 완료된 요약·정리본·AI 보정(추측) 결과를 영구 저장하지 않고 메모리에만 잠시(최대 24시간, 최대 500건, 중복 요청 방지용) 보관합니다. AI 보정(추측)은 사용자가 전사문의 `AI 보정(추측) 받기` 버튼을 누를 때만 전사 발화와 용어집을 보내며 자동으로 실행되지 않고, 돌아온 제안은 사용자가 수락하기 전까지 전사문·검색·요약·내보내기에 반영되지 않습니다. 단, 요약 실행 중 `codex` CLI는 출력 전달을 위해 실행별 임시 디렉터리(가능하면 `$XDG_RUNTIME_DIR` 메모리 기반 tmpfs, 없으면 OS 임시 경로)에 임시 파일을 생성하고 실행 종료 직후 삭제하며, `agy` CLI는 로컬 세션 생성 후 즉시 정리를 호출합니다(프로세스 강제 종료 등 비정상 종료 시 임시 파일·세션이 일시적으로 남을 수 있습니다). 브리지가 호출하는 AI CLI(예: Claude, Codex, Antigravity)의 데이터 처리는 각 서비스의 약관을 따릅니다.
- **온디바이스 전사(무료)**: 오디오 디코딩(앱 내 Rust 디코더 Symphonia 및 Android MediaCodec)·음성 구간 감지·전사·화자 분리는 전부 이 기기의 메모리 및 앱 전용 임시 공간에서만 처리하며 오디오나 전사문을 개발자·Google·외부 서버로 보내지 않습니다. 모델은 내려받을 때만 인터넷을 쓰며 Wi‑Fi 전용 설정을 따르고, 내려받은 뒤 전사 자체는 인터넷 없이 동작합니다. 전사 중간 저장(JSONL 체크포인트, 화자 분리용 임시 PCM)과 결과는 앱 전용 저장소에만 두며 완료·실패·삭제 시 정리됩니다. 모델 가중치는 저장소나 APK/AAB에 들어 있지 않고 상류 릴리스에서 SHA-256·크기를 검증해 내려받습니다. 제3자 모델 라이선스·출처는 `THIRD_PARTY_NOTICES.md`와 앱의 **설정 > 오픈소스 라이선스** 및 모델 카드에 표시합니다. 화자 분리·화자 수 지정은 베타이며 설정에서 끌 수 있습니다. 클라우드나 PC에서 전사했지만 화자가 없는 녹음은, 모델을 받아 둔 경우 전사 뒤에 이 기기에서 화자를 나눕니다. 이때도 녹음을 새로 보내지 않습니다. 임시 PCM은 끝나면 지우고, 화자를 나누려고 계산한 목소리 값은 저장하지 않습니다. 설정의 "화자가 없는 녹음은 이 기기에서 화자 분리"로 끌 수 있습니다.
- **PC 자동 저장(싱크, PC 설정에서 켠 경우만)**: PC 브리지가 완료된 요약을 사용자 PC의 Markdown 폴더, 사용자 Notion, 사용자가 PC 설정에서 직접 연결한 외부 도구로 보낸 뒤 브리지는 전사문·요약을 영구 보관하지 않습니다(백업 제외). **사용자가 PC 설정에서 직접 연결한 외부 도구로 요약이 저장될 수 있고, 그 도구가 내용을 외부 AI 서비스로 보낼 수 있습니다.** Notion 통합 토큰은 PC 환경변수 `KIROK_NOTION_TOKEN`으로만 읽고 앱·설정 파일·로그에 저장하지 않습니다. 같은 템플릿으로 다시 요약하면 같은 자리를 교체합니다. 요약 요청에는 PC가 같은 녹음을 식별할 수 있도록 녹음 식별자를 보내며, 통화 녹음은 기본 제외되며 PC 설정에서 명시적으로 켠 대상에만 저장됩니다.
- **화자 음성 지문(선택 기능, 기본 꺼짐)**: 화자 음성에서 추출한 임베딩(생체 정보 성격의 수치 벡터)과 이름·프로필은 **이 휴대폰 안에만** 저장되며(앱 내 `sherpa-onnx` 추론), 전사·요약·AI 질문·백업을 위해 개발자나 Google·PC 브리지로 전송되지 않습니다(사용자가 백업에 명시적으로 포함한 경우 제외). 녹음 구간 처리와 직접 녹음(5초) 등록은 메모리에서만 수행하고 별도 파일로 남기지 않습니다. 전사문 화자 이름 수정 시 자동 학습·2인 통화 1-탭 등록·미등록 화자 원탭 등록도 모두 기기 내부에서만 동작합니다. 기능이 켜져 있으면 화자가 나뉜 녹음(통화 포함)마다 화자별 음성 지문을 계산해, 등록된 목소리와 비교하는 데 쓰려고 이 휴대폰에 저장합니다. 이 값은 백업에 넣지 않으며, 녹음을 삭제하거나 기능을 끄면 지워집니다. 새 프로필은 사용자가 이름을 붙이거나 등록할 때만 만들어지며, 마이크로 녹음한 파일에서 이미 있는 프로필과 확실하게 일치한 목소리는 그 프로필에 자동으로 보강됩니다(프로필당 최대 3개). 통화 녹음은 자동 보강하지 않으며, 통화의 목소리는 사용자가 이름을 확인하거나 등록할 때만 프로필에 추가됩니다. 자동으로 보강된 샘플은 그 화자의 이름을 고치거나, 녹음을 삭제하거나, 전사문이 새로 만들어지면 함께 지워집니다. 설정의 “자동으로 목소리 보강”을 끄면 더 보강하지 않고, 이미 보강된 샘플은 프로필별로 지울 수 있습니다. 기능은 동의 화면에서 “켜기”를 눌러야만 켜집니다. 음성 모델이 준비되기 전에 이름을 저장하면 어느 녹음의 어느 화자인지, 내 목소리인지, 전사문이 그대로인지 확인하는 값만(이름 제외, 최대 50건) 휴대폰에 적어 두었다가 모델이 준비되면 그 목소리를 저장하며, 기능을 끄면 이 목록도 지웁니다. 이 목록은 백업에 넣지 않습니다. 모델 파일은 기능을 켤 때 공개 GitHub 릴리스(`k2-fsa/sherpa-onnx`)에서 SHA-256을 고정해 내려받으며(요청에 개인정보 없음), 온디바이스 화자 분리와 같은 파일을 함께 씁니다. 설정에서 기능을 끄거나 **설정 > 화자 · 음성 지문 > 등록된 목소리**에서 프로필/전체 삭제하면 샘플과 연결이 즉시 지워지며(녹음별 비교 값은 기능을 끄거나 녹음을 삭제할 때 지워집니다), 앱을 삭제해도 함께 지워집니다. 기능을 꺼 둔 상태에서 남아 있던 지문(이전 버전에서 끈 경우, 지문이 든 백업을 복원한 경우)도 앱을 시작할 때나 복원이 끝난 뒤 자동으로 지웁니다. 다만 이 기능을 한 번도 켜거나 끈 적이 없는 휴대폰에 지문이 든 백업을 복원하면, 나중에 켜서 쓸 수 있도록 지문이 휴대폰에 남습니다. 이전 버전에서 기능을 켜지 않고 "내 목소리 등록"만 한 경우에도 지문이 남습니다. 두 경우 모두 등록된 목소리의 전체 삭제로 지울 수 있습니다. 지운 지문은 되돌릴 수 없으며, 이미 만든 백업 파일 안의 지문은 지워지지 않으므로 필요하면 백업을 따로 삭제하세요.
- **PC 백업을 켜면** 브리지는 위 백업 데이터를 PC의 백업 폴더에 **영구 저장**합니다(위의 "요약을 영구 저장하지 않음"과 별개). 백업은 앱 상태 전체를 보관하므로 **통화 녹음의 전사·요약도 포함되며**, 요약 내보내기(싱크)처럼 통화를 가려내지 않습니다. 백업은 PC 디스크에만 저장되고 브리지가 다른 곳으로 보내지 않습니다.
- **파일·폴더 백업**은 사용자가 고른 위치(예: 클라우드 저장소 앱)에 `.kirokbackup` 파일로 저장되며, 그 위치의 데이터 처리는 해당 서비스의 약관을 따릅니다. 암호를 설정하면 AES-256-GCM으로 암호화되고(암호를 잊으면 복구할 수 없습니다), **암호를 설정하지 않으면 평문**입니다. 클라우드 앱이 파일을 올릴 때 모바일 데이터를 쓸 수 있습니다.
- **Google Drive 백업(선택, 기본 꺼짐)**: 사용자가 Google 계정을 연결하고 켠 경우에만 위 백업 데이터(선택 시 원본 오디오·첨부 사진·음성 지문 포함)를 **사용자 본인의 Google Drive**의 `Kirok 백업` 폴더에 저장합니다. 앱이 요청하는 Google 권한은 **이 앱이 만든 파일만** 접근하는 `drive.file`이며 다른 Drive 파일은 읽지 못합니다. 개발자 서버는 없고 데이터는 사용자의 Google 계정으로만 전송됩니다. 액세스 토큰은 앱이 저장하지 않고 기기의 Google Play 서비스가 관리하며 개발자에게 가지 않습니다. 암호를 설정하면 PBKDF2 기반 키로 AES-256-GCM 암호화되고(암호를 잊으면 복구할 수 없습니다), **암호를 설정하지 않으면 평문**으로 저장됩니다(건너뛰려면 확인 1회). 원본 오디오는 Wi‑Fi에서만 업로드합니다. 삭제는 앱의 **설정 > Google Drive 백업 > Drive 백업 삭제**(이 기기/전체), Google Drive에서 `Kirok 백업` 폴더 삭제, 또는 Google 계정의 서드파티 앱 액세스 해제로 할 수 있습니다. Kirok은 Google API Services User Data Policy(제한적 사용 요구 포함)를 준수합니다.
- 휴대폰과 PC 사이 연결은 HTTPS만 허용합니다(예: Tailscale의 개인 네트워크). 평문 HTTP는 차단됩니다.
- 앱 업데이트 없이 새 전사 모델 정보를 반영하기 위해, 동의 완료 후 하루 최대 1회 또는 사용자가 직접 새로고침할 때 GitHub 공개 저장소(`minchopa/kirok`)의 정적 `models.json` 파일을 조회합니다. 이 요청에는 어떤 개인정보나 기기 식별자도 포함되지 않습니다.

## 2. 기기 안에서만 동작하는 Google Play 서비스 구성요소

- **QR 코드 스캐너**(Google Code Scanner): PC 브리지 페어링 QR을 읽을 때만 사용합니다. 앱은 카메라 권한을 요청하지 않습니다.
- **글자 인식**(ML Kit Text Recognition): 녹음에 첨부한 사진의 글자를 기기 안에서 읽습니다.
- 이 구성요소들은 Google Play 서비스가 제공하며, Google이 서비스 운영을 위해 수집할 수 있는 정보는 Google의 정책을 따릅니다. 개발자는 그 정보에 접근하지 않습니다.

### Google 계정 권한 부여 (Google Drive 백업을 켠 경우만)

- Google Drive 백업을 연결하면 Google 계정 권한 부여 화면에서 **이 앱이 만든 파일만** 접근할 수 있는 권한(`drive.file`)을 요청합니다. 위의 기기 안에서만 동작하는 Play 서비스 구성요소(QR 스캐너·글자 인식)와 달리, 이 권한은 사용자가 연결을 누를 때만 Google 계정으로 부여하며, 토큰은 기기의 Google Play 서비스가 관리하고 개발자 서버로 전송되지 않습니다. 연결 해제 시 앱이 받은 권한을 철회합니다(Google Drive의 백업 파일은 남습니다).

## 3. 권한과 사용 목적

| 권한 | 목적 | 거부 시 |
|---|---|---|
| 오디오 파일 접근 (`READ_MEDIA_AUDIO`) | 기기 기본 음성·통화 녹음 폴더의 새 녹음 자동 감지 | 자동 감지만 꺼지고, 앱 안 녹음과 공유로 가져오기는 동작 |
| 알림 (`POST_NOTIFICATIONS`) | 전사·요약·백업 진행 및 완료 알림, 미디어 플레이어 알림 | 알림 없이 동작 |
| 마이크 (`RECORD_AUDIO`) | 앱 안에서 직접 녹음할 때만 | 앱 안 녹음만 불가 |
| 인터넷·네트워크 상태 (`INTERNET`, `ACCESS_NETWORK_STATE`) | 클라우드 전사 API·PC 브리지·Google Drive 백업 통신, 온디바이스 모델 내려받기, Wi‑Fi 전용 설정 확인 | 온디바이스 전사(모델 설치 후) 및 로컬 재생은 오프라인 동작 |
| 포그라운드 서비스 (`FOREGROUND_SERVICE` — 데이터 동기화·미디어 처리·미디어 재생·마이크) | 클라우드 업로드·전사·Google Drive 백업(`dataSync`), 온디바이스 전사·화자 분리(`mediaProcessing`), 화면 꺼짐 백그라운드 녹음 재생 및 시스템 미디어 알림(`mediaPlayback`), 앱 안 녹음(`microphone`) 중에만 | — |

모든 파일 접근(`MANAGE_EXTERNAL_STORAGE`), 패키지 설치(`REQUEST_INSTALL_PACKAGES`, Google Play 판 미포함), 카메라, 연락처, 위치, 전화 상태 권한은 요청하지 않습니다.

## 4. 보관과 삭제

- API 키와 PC 브리지 토큰은 Android Keystore로 암호화해 기기에만 저장합니다.
- 기기 백업·기기 간 이전(Android 자동 백업)에서 앱 데이터는 제외됩니다. Kirok의 자체 백업 기능(**설정 > Google Drive 백업 / PC 및 파일 백업**)은 이와 별개이며 사용자가 켜거나 직접 만든 경우에만 동작합니다.
- **API 키와 PC 브리지 주소·토큰은 어떤 백업에도 포함되지 않습니다.** 새 기기에서는 다시 입력·페어링합니다.
- 백업과 삭제: 앱에서 지운 녹음은 다음 PC 백업부터 삭제로 기록되어 빠지고, 이전 시점의 백업에는 보존 기간(기본 최신 10개 + 최근 14일의 하루 1개) 동안 남습니다. 즉시 지우려면 **설정 > PC 및 파일 백업 > PC 백업 삭제**를 사용하세요. 파일·클라우드에 만든 백업은 사용자가 직접 지워야 합니다. Google Drive 백업은 **설정 > Google Drive 백업 > Drive 백업 삭제**(이 기기의 백업/전체), Google Drive에서 `Kirok 백업` 폴더 삭제, 또는 Google 계정의 서드파티 앱 액세스 해제로 지울 수 있습니다. 기기를 바꾸며 이어받지 않은 이전 기기의 PC 백업은 사용자가 지울 때까지 PC에 남습니다.
- 앱에서 녹음을 삭제하면 전사문·요약·사본이 함께 삭제됩니다(기기 원본 녹음 파일은 그대로 둡니다). 앱을 삭제하면 모든 앱 데이터가 지워집니다.
- 데이터 전송 동의는 **설정 > 개인정보 > 데이터 전송 동의 철회**에서 언제든 철회할 수 있으며, 철회하면 자동 감지와 전송이 중단됩니다.

## 5. 통화 녹음

통화 녹음에는 상대방의 음성이 포함됩니다. 녹음과 그 처리가 관련 법령에 맞는지, 상대방의 동의가 필요한지는 사용자가 확인해야 합니다.

## 6. 아동

Kirok은 만 14세 미만 아동을 대상으로 하지 않습니다.

## 7. 비제휴 고지

Kirok은 독립 오픈소스 프로젝트이며 **Google LLC, Samsung Electronics 및 그 계열사와 제휴하거나 그들로부터 후원·승인을 받지 않았습니다.** Google, Gemini, Google AI Studio, Samsung, Galaxy는 각 소유자의 상표입니다.

## 8. 변경과 문의

이 방침이 바뀌면 이 문서와 앱 저장소의 변경 이력에 게시합니다. 문의는 프로젝트 GitHub 저장소의 Issues로 남겨 주세요: <https://github.com/minchopa/kirok/issues>

---

## English summary

Applies to the Android app Kirok (`io.github.stopthinkingman.kirok`, as of v0.11.0) and the PC `kirok-bridge`.

- **No developer server.** The Kirok developers do not collect, store, view, sell or share any personal data. After consent, the app may periodically (or on manual refresh) fetch a static `models.json` catalog from the public GitHub repository (`minchopa/kirok`) to update transcription model metadata; no personal data or device identifiers are sent.
- **Audio** (plus hint words: glossary terms and caller names read from file names) is sent over HTTPS only to the transcription engine chosen by the user (**Google Gemini API**, **OpenRouter / Microsoft Azure Foundry** if MAI-Transcribe 2.5 is selected, the **user's own PC bridge** if PC local transcription is selected, or processed **only on this phone** if on-device transcription is selected). On-device models (Google Play edition: Nemotron 3.5, Whisper Tiny/Large v3 Turbo, Parakeet; GitHub edition also offers SenseVoice; shared support models: Silero VAD, pyannote segmentation 3.0, 3D-Speaker CAM++) are downloaded on demand from the public `k2-fsa/sherpa-onnx` GitHub releases with pinned SHA-256/size checks; audio and transcripts are never sent to a server for on-device transcription. For Gemini, the app requests deletion of the uploaded file as soon as transcription ends; if that request fails, the file expires at Google after 48 hours. Each provider's terms apply.
- **PC automatic-save sinks (only when enabled in the PC config):** completed summaries and, if configured, transcripts are written to the user's Markdown folder, an external tool the user connected in the PC config (that tool may forward the content to an external AI service), or the user's own Notion workspace (integration token read only from the PC environment variable `KIROK_NOTION_TOKEN`). Call recordings are **excluded by default** and are delivered only to sinks with `include_call: true` (or `calls: true`) explicitly enabled in the PC config; per-recording exclusion overrides this.
- **Transcript text** and related context (title hint, length, time, speaker names, the user's notes and text recognized from attached photos, glossary, custom template instructions, Ask questions; transcript utterances and glossary for "AI correction (guess)", only when the user presses its button, never automatically, and suggestions change nothing until the user accepts them) are sent only to the **user's own PC bridge (`kirok-bridge`)** if the user pairs one. Photos leave the device only inside a backup the user turned on with photos included.
- **Glossary:** only words the user adds. Words suggested from the user's own corrections (edited utterances, find & replace) enter the glossary only when the user taps **Register**; the suggestion list and the glossary-based "guessed corrections" are computed on this device and are not sent anywhere by themselves.
- **Voice fingerprint (optional, off by default).** Speaker embeddings (biometric-like numeric vectors), voice profiles and names are computed on-device via `sherpa-onnx` and stored **on this device only**; they are never sent to the developer, Google, or the PC bridge for transcription/summarization/Ask. Audio segments and the 5-second enrollment recording are processed in memory only. While the feature is on, a fingerprint of each speaker is computed for every recording with separated speakers (calls included) and stored on this device to compare it with the enrolled voices; it is left out of backups and erased when the recording is deleted or the feature is turned off. A new profile is created only when the user names or enrolls a voice; in microphone recordings, a voice that clearly matches an existing profile is added to it automatically (at most 3 per profile). Call recordings are never added automatically: a voice from a call is added to a profile only when the user confirms or enrolls the name. Such an automatic sample is erased when the user corrects that speaker's name, deletes the recording, or the transcript is made anew. Turning off “자동으로 목소리 보강” stops further additions, and samples already added can be cleared per profile. The feature is turned on only by pressing “켜기” on the consent screen. A name saved before the voice model is ready is remembered on the device only as which speaker of which recording, whether it is the user's own voice, and a value that tells whether the transcript is still the same (never the name, at most 50); the voice is stored once the model is ready. Turning the feature off clears this list, and it is left out of backups. The ONNX model is downloaded once from the public `k2-fsa/sherpa-onnx` GitHub release with a pinned SHA-256 when the feature is enabled, and is the same file on-device speaker diarization uses. Turning the feature off or deleting profiles/clearing all in **Settings > 화자 · 음성 지문 > 등록된 목소리** erases the samples and links (the per-recording comparison values go when the feature is turned off or the recording is deleted). Fingerprints still stored while the feature is turned off (turned off in an older version, or brought back by a restored backup) are erased automatically when the app starts or the restore ends. On a phone where the feature was never turned on or off, restored fingerprints stay on the device so that they can be used once it is turned on. Fingerprints also stay if, in an older version, you only used "내 목소리 등록" (register my voice) without turning the feature on. In both cases, clearing all profiles erases them. This cannot be undone, and fingerprints inside backups already made are not erased. Voice profiles/samples are included in a manual `.kirokbackup` by default (checkbox can be unchecked) and in PC/Drive backups only when explicitly enabled; toggling off or unchecking omits them.
- **Backup (off by default).** If the user turns it on, transcripts, summaries, notes, tags, highlights, Ask history, speaker names and settings (optionally original audio and attached photos; call recordings included) are stored **permanently** in the backup folder of the **user's own PC bridge**, or written to a **file/folder the user picks** (cloud apps included; that service's terms apply; plain unless the user sets a password, AES-256-GCM if set). API keys and the bridge address/token are never backed up. Deleted recordings drop out from the next PC backup and remain in older snapshots for the retention period (default newest 10 + one per day for 14 days) unless the user deletes the PC backup. The bridge does not persist transcripts or summaries permanently (summary, cleaned-up and AI correction results stay only in an in-memory cache up to 24h / 500 entries); during execution, `codex` writes a temporary output file in a per-run temp directory (deleted immediately on exit) and `agy` cleans up its local session right after completion (abnormal termination may leave temporary artifacts until cleaned).
- Otherwise recordings, transcripts and summaries stay **on the device**. Keys are encrypted with the Android Keystore; app data is excluded from Android's automatic device backup (Kirok's own backup is separate and user-initiated).
- **On-device transcription (free):** audio decoding (in-app Rust decoder Symphonia / Android MediaCodec), VAD, transcription and speaker diarization (beta, optional) run locally on the phone; model weights are hosted upstream (not bundled) and verified by pinned SHA-256. Temporary PCM and JSONL checkpoints stay in app-private storage and are cleaned up on completion, failure, or deletion. Third-party model licenses and attributions are listed in `THIRD_PARTY_NOTICES.md` and in Settings > Open-source licenses. A recording transcribed elsewhere without speakers is separated into speakers on this phone afterwards, once the models have been downloaded; the recording is not sent anywhere again, the temporary PCM is deleted at the end, the voice values computed for the separation are not stored, and it can be turned off in the settings.
- **Foreground services & media playback:** foreground services are used only during active cloud upload/transcription or Drive backup (`dataSync`), on-device transcription/diarization (`mediaProcessing`), background recording playback with media notification (`mediaPlayback`), and active in-app recording (`microphone`).
- On-device Google Play services components (Code Scanner for pairing QR, ML Kit text recognition) are used; the app requests no camera, contacts, location, or `MANAGE_EXTERNAL_STORAGE` permission (and `REQUEST_INSTALL_PACKAGES` is excluded from the Google Play build).
- **Google Drive backup (optional, off by default):** only if the user connects a Google account and turns it on, the backup data above (optionally original audio, photos and voice profiles/samples) is uploaded to the **user's own Google Drive** in the `Kirok 백업` folder. The app requests `drive.file` (only files created by this app) and cannot read other Drive files. There is no developer server; tokens are managed by Google Play services on the device and never reach the developer. AES-256-GCM (PBKDF2-derived key) when a password is set (unrecoverable if forgotten); plaintext if the user skips the password after confirmation. Original audio uploads over Wi‑Fi only. Delete via Settings > Google Drive Backup > Drive backup delete, the Drive folder, or Google Account third-party access removal. Kirok complies with the Google API Services User Data Policy, including the Limited Use requirements.
- Permissions can be refused; the app stays usable (in-app recording and share import keep working).
- Kirok is **not affiliated with, endorsed or sponsored by Google or Samsung**.
- Contact: GitHub Issues at <https://github.com/minchopa/kirok/issues>.
