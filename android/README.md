# Kirok (키록) — Android 앱

Kotlin + Jetpack Compose 앱. 기기의 음성·통화 녹음을 자동 감지해 **사용자 본인의 Gemini API 키**로 폰에서 직접 전사하고,
전사 텍스트만 사용자가 직접 연결한 **PC 브리지**(`../bridge`, `kirok-bridge`)로 보내 요약을 받는다. 개발자 서버는 없다.

- `applicationId` / `namespace`: `io.github.stopthinkingman.kirok` (debug 빌드는 `.debug` 접미사로 나란히 설치 가능)
- `minSdk 33` / `targetSdk 36` / `compileSdk 36` (Google Play: 2026-08-31부터 새 앱·업데이트는 Android 16(API 36) 이상 타깃 필수)
- 현재 버전: `versionCode 3` / `versionName 0.2.1`
- 서버 주소·토큰·API 키는 모두 온보딩/설정에서 입력한다(코드에 개인 주소·기기명 없음).

## 구조

```
app/src/main/java/io/github/stopthinkingman/kirok/
  data/model     상태 머신, 녹음 파일명 파서(RecorderFilenameParser), 전사/요약 모델
  data/db        Room (DB 파일 kirok.db, 스키마는 app/schemas/ 에 내보냄)
  data/prefs     DataStore + Android Keystore(AES-256-GCM) 암호화 설정 저장
  data/budget    월간 예산 가드, 셀룰러 한도, Wi-Fi 전용
  network/gemini Files API 업로드 → 전사 폴링 → 원격 파일 삭제
  network/bridge kirok-bridge HTTP 클라이언트, 페어링 QR {"v":1,"type":"kirok-bridge",...}
  recorder/      앱 안 녹음 (Recordings/Kirok/ 에 저장)
  worker/        감지·전사·요약 WorkManager 작업
  ui/            onboarding(동의 → 권한(건너뛰기 가능) → API 키 3단계 튜토리얼 → PC 연결(선택)),
                 home(+시작 체크리스트 카드), detail, settings(+도움말) …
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

AGP 8.7은 API 36을 공식 지원 목록에 올리기 전 버전이라 `gradle.properties`의 `android.suppressUnsupportedCompileSdk=36`로 경고를 끈다.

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
   source ~/.local/share/kirok-keystore/signing.env
   set +a
   ./gradlew assembleGithubRelease --no-daemon --max-workers=2 -Dorg.gradle.jvmargs="-Xmx2g"
   ./gradlew bundlePlayRelease --no-daemon --max-workers=2 -Dorg.gradle.jvmargs="-Xmx2g"
   "$ANDROID_HOME/build-tools/36.0.0/apksigner" verify app/build/outputs/apk/github/release/app-github-release.apk
   "$JAVA_HOME/bin/jarsigner" -verify app/build/outputs/bundle/playRelease/app-play-release.aab
   ```

GitHub 배포판은 앱 시작 시 24시간 간격으로 최신 릴리스를 확인한다. 릴리스 태그는 `v0.2.1` 형식으로 지정하고, 서명된 APK를 `kirok-0.2.1-github-release.apk`로 복사한 뒤 같은 디렉터리에서 `sha256sum kirok-0.2.1-github-release.apk > SHA256SUMS`를 실행해 두 파일을 함께 게시한다. Play 배포판은 자체 업데이트 코드와 패키지 설치 권한을 포함하지 않는다.

## Google Play 업로드

1. **applicationId는 첫 업로드 후 바꿀 수 없다.** `io.github.stopthinkingman.kirok`이 최종인지 확인한 뒤 올린다.
2. Play Console에서 앱 생성 → **Play 앱 서명** 사용 → 업로드 키로 서명한 `app-play-release.aab` 업로드(내부 테스트 트랙부터).
3. 매 업로드마다 `app/build.gradle.kts`의 `versionCode`를 올린다.
4. 스토어 등록정보
   - 앱 이름 `Kirok` / 한국어 `키록`. 이름·아이콘·스크린숏에 Google·Samsung·Gemini 상표를 쓰지 않는다.
   - 설명에 비제휴 고지: "Kirok은 Google·삼성과 제휴하거나 승인받은 앱이 아닙니다."
   - 개인정보처리방침 URL: 저장소의 [`PRIVACY_POLICY.md`](../PRIVACY_POLICY.md) 공개 URL.
5. **데이터 보안 양식**: 개발자 서버 수집 없음. 오디오는 사용자가 지정한 서비스(Google Gemini API, 사용자 키)로, 전사 텍스트는 사용자 PC로 전송 — 전송 중 암호화(HTTPS), 판매·광고 공유 없음, 앱 삭제로 데이터 삭제.
6. **권한·정책 신고**
   - `FOREGROUND_SERVICE_DATA_SYNC`: 업로드·전사가 실제로 진행되는 동안만 사용.
   - `FOREGROUND_SERVICE_MICROPHONE` / `RECORD_AUDIO`: 사용자가 시작한 앱 안 녹음 중에만 사용.
   - `READ_MEDIA_AUDIO`: 기기 녹음 폴더의 새 녹음 감지. 거부해도 앱 진입·앱 안 녹음·공유 가져오기가 동작한다(온보딩 `나중에 허용`).
   - `MANAGE_EXTERNAL_STORAGE`, 배터리 최적화 예외 직접 요청 팝업은 쓰지 않는다(앱 정보 화면 안내만).
7. **심사용 안내**: 전사에는 Gemini API 키가 필요하므로 앱 액세스 항목에 테스트용 키 입력 방법(또는 심사용 키)을 적는다. PC 브리지는 선택 기능이라고 명시한다.

## 실기기 확인이 필요한 항목

- 통화 녹음의 MediaStore 색인 여부와 실제 `RELATIVE_PATH`(제조사·OS 버전·언어별). 색인되지 않으면 설정 → 감지 폴더 → 폴더 선택(SAF).
- 콘텐츠 트리거 지연, 제조사 절전 정책에서 주기 작업 생존 여부.
- Android 16 엣지 투 엣지 강제 적용에서 화면 여백(앱은 `enableEdgeToEdge` + `safeDrawingPadding` 사용).
