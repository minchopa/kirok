# Kirok (키록) — Android 앱

Kotlin + Jetpack Compose 앱. 기기의 음성·통화 녹음을 감지하고 설정에서 선택한 엔진으로 전사한다. 요약을 사용하면 전사문을 사용자가 연결한 PC 브리지로 보낸다. 이 버전은 개발자에게 아무것도 보내지 않는다.

| 엔진 | 오디오 전송 대상 | 예상 비용 | 사용 조건 |
|---|---|---|---|
| Gemini Transcribe 1 (기본) | Google | 약 $0.19/시간 | Gemini 키, 화자 분리는 15분 이하(더 긴 녹음은 전사 뒤 이 기기에서 나눔, 모델 필요) |
| MAI-Transcribe 2.5 | OpenRouter 경유 Microsoft Azure 또는 Azure 직접 연결 | 약 $0.10/시간 | 제공자별 키, Azure는 Speech 엔드포인트 필요, 2시간 이하 |
| Cohere Transcribe 2.0 Nano | 내 PC의 kirok-bridge | 무료 | 브리지 로컬 전사 활성화 필요, 용어집 미지원. 화자는 전사 뒤 이 기기에서 나눔(모델 필요) |
| 이 기기에서 전사(무료, 온디바이스) | 이 기기(sherpa-onnx, TinyASR) | 무료 | 모델을 골라 내려받음(SHA-256 검증). 화자 분리 베타·화자 수 지정, 용어집 미지원. Play 판은 SenseVoice 숨김 |

새 전송 대상은 선택할 때 동의를 받는다. MAI 데이터 보관은 [OpenRouter](https://openrouter.ai/privacy)와 [Microsoft](https://privacy.microsoft.com/privacystatement) 정책을 따른다. MAI, Gemini, PC 전사가 서버 오류(5xx, 408)를 보내거나 응답을 잃으면 추정 과금을 유지하고 한 번만 자동으로 다시 보낸다("실패하면 한 번 더 보내기"를 끄면 보내지 않는다). 같은 소리 구간은 앱이 스스로 최대 2번까지만 보내며, 읽을 수 없는 결과와 400, 401 같은 거절은 자동으로 다시 보내지 않는다. 요청이 많아 거절된 경우(429)와 연결하지 못한 경우는 요금이 없어 이 횟수에 넣지 않고, 첫 실패부터 48시간 동안 간격을 두고 다시 시도한다. 한 번이라도 보낸 녹음은 전사 엔진이나 MAI 제공자가 바뀌면 멈추고 확인을 받는다. 7분이 넘는 녹음은 다시 보낼 때 약 5분씩 나누고, OpenRouter에서는 60분이 넘거나, 7분이 넘으면서 변환한 파일이 25MB를 넘으면 처음부터 나눈다. Azure이거나 7분 이하이면 변환한 파일이 25MB를 넘을 때 보내지 않고 안내한다. 끝난 부분은 다시 보내지 않는다. 화자는 2시간 이하에서 항상 MAI에 요청한다. 나눠 보낸 녹음은 부분마다 화자 번호가 다르므로, CAM++ 모델이 있으면 이 기기에서 목소리를 비교해 같은 사람을 잇는다(녹음 길이에 따라 최대 2분~약 5분, AMR·HE-AAC·Opus 제외). 잇지 못하면 화자 없이 저장한다. 요약은 이 기기의 화자 분리를 기다리지 않는다. 직접 다시 시도하면 추가 비용이 들 수 있다. 로컬 전사는 실패해도 유료 서비스로 자동 전환하지 않는다.

- `applicationId` / `namespace`: `io.github.stopthinkingman.kirok` (debug 빌드는 `.debug` 접미사로 나란히 설치 가능)
- `minSdk 33` / `targetSdk 36` / `compileSdk 36` (Google Play: 2026-08-31부터 새 앱·업데이트는 Android 16(API 36) 이상 타깃 필수)
- 현재 버전: `versionCode 31` / `versionName 0.15.1`
- 서버 주소·토큰·API 키는 모두 온보딩/설정에서 입력한다(코드에 개인 주소·기기명 없음).

## 구조

```
app/src/main/java/io/github/stopthinkingman/kirok/
  data/model     상태 머신, 녹음 파일명 파서(RecorderFilenameParser), 전사/요약 모델
  data/db        Room (DB 파일 kirok.db, 스키마는 app/schemas/ 에 내보냄)
  data/prefs     DataStore + Android Keystore(AES-256-GCM) 암호화 설정 저장
  data/budget    월간 예산 가드, 셀룰러 한도, Wi-Fi 전용
  data/backup    v0.4.0 백업·복원: 내용 주소 형식(유닛·전역·사진 객체), backup_dirty 변경 표시(트리거, Room 스키마 밖),
                 복원 엔진(정규화 → 병합 → ID 재배치, 단일 트랜잭션 + FTS rebuild + 중단 복구),
                 .kirokbackup ZIP·.enc(PBKDF2 600k + AES-256-GCM 64KB 청크), 자리표시자 kirok-restored://,
                 v0.6.0 DriveBackup(순수 로직: dirty_seq+내용 지문, resumable 상태, 오디오 (sha,keyId)), DriveRestore
  data/gdrive    v0.6.0 DriveAuth 인터페이스 + PlayDriveAuth(Play 서비스 AuthorizationClient, 앱에 클라이언트 ID 없음)
  network/gdrive DriveClient(OkHttp REST v3, resumable 8MiB 조각, Range 내려받기, 재시도·401·쿼터 처리)
  network/stt    엔진 선택, 오디오 변환, MAI·PC 브리지 전사 및 Gemini 어댑터, ondevice/(카탈로그·다운로더·스트리밍 디코더·VAD·sherpa 엔진·화자 분리·체크포인트)
  network/gemini Files API 업로드 → 전사 폴링 → 원격 파일 삭제
  network/bridge kirok-bridge HTTP 클라이언트, 페어링 QR {"v":1,"type":"kirok-bridge",...},
                 BackupClient(/v1/backups/*: check → PUT(Expect: 100-continue) → commit, Range 이어받기)
  recorder/      앱 안 녹음 (Recordings/Kirok/ 에 저장)
  worker/        감지·전사·요약 WorkManager 작업, BackupWorker(kirok_backup, KEEP + 2분), DriveBackupWorker(kirok_gdrive_backup, KEEP + 10분),
                 RestoreAudioWorker(기기 SHA 일치 먼저 → Drive/PC에서 Range 이어받기)
  ui/            onboarding(동의 → 권한(건너뛰기 가능) → 엔진 선택 → 키 또는 PC 연결),
                 → 이전 기록 가져오기(복원), home(+시작 체크리스트 카드), detail, settings(+도움말),
                 backup(설정 > 백업, 복원 미리보기) …
```

처리 흐름: `DETECTED → (SKIPPED) → QUEUED → UPLOADING → TRANSCRIBING → TRANSCRIBED → SUMMARY_PENDING → SUMMARIZING → DONE`,
실패 시 `RETRYING`(자동 백오프) / `NEEDS_ACTION`(사용자 조치).

## 빌드

필요: JDK 17+ (21 권장), Android SDK `platforms;android-36`, `build-tools;36.0.0`.

```bash
cd android
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk     # 또는 local.properties 의 sdk.dir

./gradlew testGithubDebugUnitTest testPlayDebugUnitTest      # JVM 단위 테스트
./gradlew assembleGithubDebug          # app/build/outputs/apk/github/debug/app-github-debug.apk
./gradlew assembleGithubRelease  # app/build/outputs/apk/github/release/app-github-release.apk
./gradlew bundlePlayRelease      # app/build/outputs/bundle/playRelease/app-play-release.aab
```

오디오 디코드 코어와 TinyASR(`android/rust/kirok-audio`, `android/rust/tinyasr`, Rust)은 Gradle이 `cargo ndk`로 함께 빌드해 `libkirok_audio.so`를 APK에 넣는다. 필요한 것:

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi
cargo install cargo-ndk --locked          # ~/.cargo/bin, sudo 불필요
# Android NDK: ANDROID_NDK_HOME, 없으면 $ANDROID_HOME/ndk/ 의 최신 버전을 쓴다
```

Rust 없이 빌드하려면 `-Pkirok.rust=false`를 붙인다. 그러면 .so가 빠지고 앱은 모든 파일을 기존 MediaCodec 경로로 디코드한다. 이 코어는 Symphonia(MPL-2.0)를 수정 없이 링크한다. 고지는 `THIRD_PARTY_NOTICES.md`에 있다.

AGP 8.7은 API 36을 공식 지원 목록에 올리기 전 버전이라 `gradle.properties`의 `android.suppressUnsupportedCompileSdk=36`로 경고를 끈다.

### Google Drive 백업을 직접 빌드할 때

앱에는 OAuth 클라이언트 ID·시크릿이 없다. 직접 빌드한 앱에서 Google Drive 백업을 쓰려면 본인 Google Cloud 프로젝트에 Android OAuth 클라이언트를 등록해야 한다. Google은 앱의 패키지 이름 + 서명 인증서 SHA-1 조합으로 앱을 식별하므로, 앱 코드나 설정 파일에 넣을 값은 없다. `google-services.json`·`client_secret*.json`도 만들거나 내려받지 않는다. 비용은 들지 않는다.

1. [Google Cloud Console](https://console.cloud.google.com/)에서 새 프로젝트를 만든다(이름은 자유, 예: `my-kirok`). 아래 클라이언트는 모두 이 한 프로젝트에 만든다.
2. API 및 서비스 > 라이브러리에서 Google Drive API를 사용 설정한다.
3. OAuth 동의 화면(Google 인증 플랫폼)을 구성한다.
   - 브랜딩: 앱 이름, 사용자 지원 이메일(본인 주소), 필요하면 홈페이지·개인정보처리방침 URL.
   - 대상: 외부(External).
   - 데이터 액세스: 범위 `https://www.googleapis.com/auth/drive.file` 하나만 추가한다(앱이 직접 만든 파일만 접근하는 비민감 범위).
4. 클라이언트 > 클라이언트 만들기 > Android를 서명마다 하나씩 만든다.
   - 패키지 이름: 디버그 빌드 `io.github.stopthinkingman.kirok.debug`, 릴리스 빌드 `io.github.stopthinkingman.kirok`(패키지 이름을 바꿔 빌드했다면 그 이름).
   - SHA-1 인증서 지문: 본인이 빌드에 쓰는 서명 키의 SHA-1. 다른 사람의 키나 공개 APK의 값을 쓰면 본인 빌드는 연결되지 않는다.

     ```bash
     # 디버그 빌드(Android SDK 기본 디버그 키)
     keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android -keypass android | grep SHA1

     # 릴리스 빌드(본인 키스토어; 경로·별칭은 자리표시자)
     keytool -list -v -keystore /path/to/your-release.jks -alias your-key-alias | grep SHA1

     # 이미 빌드한 APK에서 읽기
     apksigner verify --print-certs app-release.apk | grep SHA-1
     ```

     출력의 `AA:BB:CC:…` 형식 값을 그대로 붙여 넣는다. Google Play 앱 서명을 쓰면 Play Console > 앱 무결성 > 앱 서명 키 인증서의 SHA-1을 별도 클라이언트로 추가한다. 다른 PC에서 디버그 빌드를 하면 그 PC의 디버그 키 SHA-1도 추가한다.
   - 만든 뒤 표시되는 클라이언트 ID는 앱에 넣지 않는다(JSON 다운로드도 필요 없다).
5. 게시 상태를 정한다.
   - 테스트: 대상 > 테스트 사용자에 본인 Google 계정을 추가하면 바로 쓸 수 있다. 테스트 상태에서는 연결이 주기적으로(약 7일) 만료되어 다시 연결해야 할 수 있다.
   - 프로덕션: 대상 > 게시 상태에서 프로덕션으로 전환하면 테스트 사용자 제한과 주기적 만료가 없어진다. `drive.file`처럼 비민감 범위만 쓰면 보통 별도 검증 심사 없이 전환된다.
6. 앱의 설정 > 백업에서 계정을 연결한다. "인증 설정 오류 (코드 10)"가 보이면 패키지 이름·SHA-1 조합이 등록되지 않은 것이다.

같은 프로젝트에 여러 서명 클라이언트를 두면 그 빌드들은 서로가 만든 백업 파일을 본다. 프로젝트가 다르면 서로의 백업을 볼 수 없다.

## 사이드로드 설치 (테스트)

```bash
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk
```

## 릴리스 서명

1. 업로드 키 생성(최초 1회). 저장소 밖 안전한 곳에 보관하고 절대 커밋하지 않는다:
   ```bash
   keytool -genkeypair -v -keystore ~/keys/kirok-upload.jks \
     -alias upload -keyalg RSA -keysize 4096 -validity 10000
   ```
2. 저장소 밖의 서명 환경 파일에 `KIROK_STORE_FILE`(절대 경로), `KIROK_STORE_PASSWORD`, `KIROK_KEY_ALIAS`, `KIROK_KEY_PASSWORD`를 설정한다. 하나라도 없으면 미서명 빌드가 생성된다.
3. 다음 명령으로 빌드와 서명 검증을 진행한다.
   ```bash
   set -a
   source /path/outside/repo/signing.env
   set +a
   ./gradlew assembleGithubRelease --no-daemon --max-workers=2 -Dorg.gradle.jvmargs="-Xmx2g"
   ./gradlew bundlePlayRelease --no-daemon --max-workers=2 -Dorg.gradle.jvmargs="-Xmx2g"
   "$ANDROID_HOME/build-tools/36.0.0/apksigner" verify app/build/outputs/apk/github/release/app-github-release.apk
   "$JAVA_HOME/bin/jarsigner" -verify app/build/outputs/bundle/playRelease/app-play-release.aab
   ../scripts/check-report-address.py none app/build/outputs/apk/github/release/app-github-release.apk
   ../scripts/check-report-address.py none app/build/outputs/bundle/playRelease/app-play-release.aab
   ```
   마지막 두 줄은 산출물에 `relay/` 서버의 주소가 없는지 확인한다. 이 버전은 GitHub release와 Play 모두 주소가 없어야 한다. 시험용 서버로 보내는 빌드는 `assembleGithubPerf -Pkirok.reportStaging=true`뿐이고 `staging`으로 확인한다.

GitHub 배포판은 앱 시작 시 24시간 간격으로 최신 릴리스를 확인한다. 릴리스 태그는 `v1.2.3` 형식으로 지정한다. GitHub용 APK는 ABI별로 나눠 만든다: `scripts/build-github-apks.sh`가 `-Pkirok.abiSplit=true`로 빌드해 `dist/github/<버전>/`에 `kirok-<버전>-github-release.apk`(arm64-v8a), `kirok-<버전>-github-release-armeabi-v7a.apk`(32비트), 두 파일의 `SHA256SUMS`를 만들고 `apksigner verify`까지 실행한다. 세 파일을 함께 게시한다. arm64 APK가 예전 이름을 그대로 쓰므로 분할 전 버전의 앱도 arm64 APK를 받는다. 분할 전 버전을 쓰는 32비트 전용 기기는 앱 안 업데이트로 받은 arm64 APK를 설치하지 못하므로 32비트 APK를 한 번 직접 내려받아야 한다. 이 속성 없이 빌드하면(디버그, Play AAB) 지금처럼 두 ABI를 담은 파일 하나가 나온다. Play 배포판은 자체 업데이트 코드와 패키지 설치 권한을 포함하지 않는다.

## Google Play 업로드

1. applicationId는 첫 업로드 후 바꿀 수 없다. `io.github.stopthinkingman.kirok`이 최종인지 확인한 뒤 올린다.
2. Play Console에서 앱 생성 → Play 앱 서명 사용 → 업로드 키로 서명한 `app-play-release.aab` 업로드(내부 테스트 트랙부터).
3. 매 업로드마다 `app/build.gradle.kts`의 `versionCode`를 올린다.
4. 스토어 등록정보
   - 앱 이름 `Kirok` / 한국어 `키록`. 이름·아이콘·스크린숏에 Google·Samsung·Gemini 상표를 쓰지 않는다.
   - 설명에 비제휴 고지: "Kirok은 Google·삼성과 제휴하거나 승인받은 앱이 아닙니다."
   - 개인정보처리방침 URL: 저장소의 [`PRIVACY_POLICY.md`](../PRIVACY_POLICY.md) 공개 URL.
5. 데이터 보안 양식: 개발자 서버 수집 없음. 오디오는 사용자가 지정한 서비스(Google, OpenRouter·Azure, 내 PC 또는 이 기기 안에서만(온디바이스))으로 처리되고, 전사 텍스트는 사용자 PC로 전송 — 전송 중 암호화(HTTPS), 판매·광고 공유 없음, 앱 삭제로 데이터 삭제. 온디바이스 모델은 공개 GitHub 릴리스에서 내려받으며(고정 SHA-256), PC 자동 저장(Markdown·Notion 등)은 사용자가 PC 설정에서 켠 경우만 동작하고 통화 녹음은 기본 제외(싱크별 `include_call: true` 명시 시에만 저장)된다.
6. 권한·정책 신고
   - `FOREGROUND_SERVICE_DATA_SYNC` · `FOREGROUND_SERVICE_MEDIA_PROCESSING`: 업로드·전사가 실제로 진행되는 동안만 사용(온디바이스 전사는 Android 15+에서 미디어 처리 유형 우선).
   - `FOREGROUND_SERVICE_MICROPHONE` / `RECORD_AUDIO`: 사용자가 시작한 앱 안 녹음 중에만 사용.
   - `READ_MEDIA_AUDIO`: 기기 녹음 폴더의 새 녹음 감지. 거부해도 앱 진입·앱 안 녹음·공유 가져오기가 동작한다(온보딩 `나중에 허용`).
   - `MANAGE_EXTERNAL_STORAGE`, 배터리 최적화 예외 직접 요청 팝업은 Play 판에서 쓰지 않는다(설정 목록만 연다). GitHub 판은 시스템 창으로 직접 요청한다.
7. 심사용 안내: 기본 Gemini 엔진을 사용하려면 앱 액세스 항목에 테스트용 키 입력 방법(또는 심사용 키)을 적는다. 로컬 전사와 요약에는 PC 브리지가 필요하다고 명시한다.

## 실기기 확인이 필요한 항목

- 통화 녹음의 MediaStore 색인 여부와 실제 `RELATIVE_PATH`(제조사·OS 버전·언어별). 색인되지 않으면 설정 → 감지 폴더 → 폴더 선택(SAF).
- 콘텐츠 트리거 지연, 제조사 절전 정책에서 주기 작업 생존 여부.
- Android 16 엣지 투 엣지 강제 적용에서 화면 여백(앱은 `enableEdgeToEdge` + `safeDrawingPadding` 사용).

### 백업·복원 (v0.4.0)

`BackupAuxTableTest`(A-0)는 계측 테스트라 `./gradlew connectedGithubDebugAndroidTest`로 기기에서 실행한다.

- V-1: Google Drive·OneDrive·Nextcloud·로컬 저장소 각각에서 백업 파일 만들기, 파일 열기(복원), 폴더 지정이 되는지와 100MB 파일 쓰기 시간.
- V-2: Tailscale을 켠 상태에서 Wi‑Fi 복귀 시 보류된 백업이 깨어나는지.
- V-3: 녹음 500개 기준 첫 백업·증분 백업 시간, 복원 시간, 최대 메모리.
- V-4: 다른 기기로 복원 → 재생·검색·질문·요약 다시 만들기 → 24시간 동안 자동 전사 0건(비용 장부 변화 없음).
- V-5: 같은 기기 재설치 후 복원 → 원래 파일이 SHA 검증으로 다시 연결되는지.
- V-6: 복원 도중 앱 강제 종료 → 다시 열었을 때 상태("복원이 중단되었습니다" 또는 사진 이동 이어서 완료).
- V-7: Android 15의 `dataSync` 포그라운드 시간 제한에서 큰 오디오 백업이 끊고 이어가는지.
- V-8: `tailscale serve` 경유로 500MB 오디오 `PUT`(Expect: 100-continue 응답 포함)과 Range 다운로드가 끝까지 되는지.

### Google Drive 백업·복원 (v0.6.0)

2026-12-18 실기기 확인(Alldocube iPlay60 mini Pro, Android 14, Console 프로덕션): M0 G-1①~④·G-2ⓐⓑ·G-3 통과. M6-1~M6-5, M6-6(github 릴리스 서명 빌드 연결) 통과. 남은 것: Play App Signing SHA-1 등록 뒤 play 빌드 연결 확인, M6-7(독립 검토·공개 미러 푸시·릴리스). 표의 항목은 확인 절차 기록으로 남긴다.

- G-1: ① 화면에서 연결 → `about` 호출 성공(Android 클라이언트만 등록한 상태; 실패하면 같은 프로젝트에 Web 클라이언트 추가 후 재확인) ② 앱 강제 종료 후 WorkManager에서 화면 없이 토큰 획득 + 작은 파일 업로드 ③ 70분 이상 지난 뒤(토큰 만료 후) 같은 실행 성공 ④ Google 계정 설정에서 액세스를 해제한 뒤 실행 → `hasResolution() == true`, 업로드 없음.
- G-2: 디버그 빌드가 만든 파일이 ⓐ 앱 데이터 삭제 후 재연결 ⓑ 릴리스 서명 빌드(다른 클라이언트, 같은 프로젝트)에서 `files.list`로 보이는지.
- G-3: `appProperties` 키+값 바이트 한도와 `q` 검색 동작.
- M6-1: 암호 설정 → 자동 백업 → Drive 웹에서 `Kirok 백업` 폴더·파일 확인.
- M6-2: 그 파일을 Drive 앱으로 내려받아 "파일에서 복원"으로 열림(앱 없이 꺼낼 수 있음 확인).
- M6-3: 500MB급 오디오 업로드 도중 앱 강제 종료·Wi‑Fi 끊기 → 이어 올리기, 재업로드 없음.
- M6-4: 앱 데이터 삭제(또는 다른 기기) → 연결 → "Google Drive에서 복원" → 암호 → 미리보기 → 복원 → 오디오 연결. 복원 뒤 자동 전사·요약·과금 0건.
- M6-5: 과금 네트워크 + Wi‑Fi 전용에서 보류, Wi‑Fi 복귀 시 자동 재개.
- M6-6: github 릴리스 서명 빌드에서 연결 성공(SHA-1 등록 확인). play 빌드는 Play App Signing SHA-1 등록 뒤.
- M6-7: 독립 검토(§12) 통과 뒤에만 공개 미러 푸시·릴리스(사용자 승인).
