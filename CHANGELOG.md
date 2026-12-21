# 업데이트 기록 (Changelog)

## v0.9.2
- `Cohere Transcribe 2.0 Nano (PC 로컬)` 전사 정식 지원: `kirok-bridge`에 CPU 전용 프로덕션 로컬 STT 러너(`float32`, 유휴 메모리 자동 해제, `ffmpeg` 디코딩, 35초 초과 순차 청킹, 10ms 단어·세그먼트 타임스탬프, `clean`/`verbatim` 모드)와 `systemd --user` 서비스 추가
- `kirok-bridge`에서 `transcript_mode`(`clean`/`verbatim`) 전달 지원 및 기본 업데이트 저장소(`updates.repo`)를 `minchopa/kirok`으로 정리
- 앱의 전사 모델·AI 분석 및 PC 브리지·도움말 화면에서 `Cohere Transcribe 2.0 Nano (PC 로컬)` 상태 표시와 설정 안내 추가

## v0.9.1
- 설정 > 도움말 및 전사 모델 화면의 API 키 발급 안내에 실제 지원하는 제공사 3종(Google Gemini AI Studio · OpenRouter · Microsoft Azure Foundry Speech)의 공식 경로·발급 단계·용도 안내 추가
- 녹음 상세 화면 상단에 표시되던 불필요한 전사 엔진 문구 제거
- 홈 첫 화면 상단 상태 줄에서 "이번 달 비용" 표시 제거(상태 시트와 설정의 비용·예산 확인 기능은 유지)

## v0.9.0
- 요약 탭에서 내 메모·표시를 "직접 작성"으로 묶어 접고 펼치며, AI가 만든 요약과 아이콘·문구로 구분표시
- 메모·표시가 50개를 넘으면 앞의 일부만 요약에 반영됐다는 안내 표시
- 플레이어 바의 표시 버튼으로 중요한 순간을 필터·인라인 발화와 함께 모아 보고 이전/다음으로 이동
- 시간 정보가 있는 전사가 없는 녹음에서 표시로 이동할 때 전사문 탭으로 강제 전환되던 문제 수정
- 할 일의 더보기 메뉴에서 캘린더 일정 초안 열기(제목·날짜·종일/시각만 전달)
- 녹음 화면에 최근 순간 칩 추가(메모 첫 줄·표시·사진, 자동 일시정지 표시는 제외)

## v0.8.0
- 이 폰 전사: 앱 녹음을 포함한 AAC-LC · MP3 · WAV · FLAC 파일을 앱 안의 Rust 디코더(Symphonia, MPL-2.0)로 읽어 더 빠르게 처리(시험 태블릿에서 60분 48kHz 녹음 측정: 전사 약 21분 → 5분 10~30초, 정답 자막 기준 정확도 차이 없음). 그 밖의 형식(AMR · HE-AAC v1/v2 · Opus 등)은 기존 MediaCodec 경로를 그대로 사용하고, 파일이 중간에 손상돼 Rust 디코더가 멈추면 MediaCodec으로 처음부터 다시 전사

## v0.7.0
- 이 폰 전사: 오디오를 한 번만 디코딩해 PCM 임시 파일로 화자 분리에 재사용(60분 녹음 화자 분리 OOM 해결, `largeHeap`), 화자 분리를 건너뛴 이유를 상세 화면에 표시
- 이 폰 전사 체크포인트를 추가 전용 JSONL(v2)로 변경해 기록량을 크게 줄임(기존 v1 체크포인트도 이어서 처리)
- 오디오 리샘플러 배열화와 청크 복사 제거, 화자 분리 기본 2스레드, 시작 전 예상 시간 표시, 긴 녹음 화자 분리를 충전 중에만 하는 설정 추가
- 로컬 음성 지문 추론을 sherpa-onnx로 옮기고 별도 ONNX Runtime 라이브러리를 제거(임베딩 동일, 기존 프로필 그대로 사용, arm64 APK 약 72MB → 36MB)
- 새로 설치한 기기에서 이 폰 전사 모델이 "저장 공간이 부족합니다"로 내려받아지지 않던 문제 수정
- GitHub 배포 APK를 ABI별(arm64-v8a · armeabi-v7a)로 분리하고 업데이트 확인이 기기 ABI에 맞는 파일을 고르도록 변경(Play AAB는 그대로)

## v0.6.2
- 시스템 미디어 플레이어 알림(MediaSession · MediaStyle · 백그라운드 재생 유지 · ±10초 탐색) 및 앱 하단 미니 플레이어 추가
- 녹음 화면 전면 개편(실시간 파형 · 모노스페이스 타이머 · 하단 컨트롤 시트 · 라이트/다크 지원)
- 0-마찰 음성 지문 등록 UX(전사문 화자 이름 수정 시 자동 학습 · 2인 통화 1-탭 등록 · 최근 녹음 미등록 화자 원탭 등록 · 5초 직접 녹음)
- 전사 모델 화면 화자 수 선택 시트가 열리지 않던 문제 수정

## v0.6.1
- 설정 화면 전면 개편(Inset Grouped 계층 구조 · 컬러 아이콘 배지 · 11개 서브 화면 · 오픈소스 라이선스 단일 화면 통합)

## v0.6.0
- Android 앱 내 Google Drive 직접 자동 백업·원클릭 복원(`drive.file`, PBKDF2/AES-GCM 암호화, 오디오 증분 업로드, 이어 올리기, 휴지통 복구 가드)

## v0.5.0 (kirok-bridge v0.6.0)
- 이 폰에서 무료 온디바이스 전사(`sherpa-onnx`: SenseVoice · Whisper Tiny · Whisper Large v3 Turbo · Nemotron 3.5 · Parakeet) 및 API 비용 0원 모드 프리셋
- 폰 화자 분리(베타) 및 PC 자동 저장 연결(Markdown · Hindsight · Notion, 통화 녹음 기본 제외 · 싱크별 명시 설정)
- 브리지 요약 프롬프트에 불명확 전사 단어 문맥 추정 보정 규칙 추가 및 시간당 요약 호출 상한(기본 30회) 도입

## v0.4.1 (kirok-bridge v0.5.1)
- 로컬 음성 지문(ONNX Runtime) 기반 화자 자동 식별 추가 및 보안 핫픽스

## v0.4.0 (kirok-bridge v0.5.0)
- 로컬 PC(`kirok-bridge`) 자동 백업 + `.kirokbackup` 파일 백업·원클릭 복원

## v0.3.2
- AI 화자 자동 식별 및 통화 포함 녹음 유형 자동 분류

## v0.3.1
- Gemini + MAI-Transcribe 2.5 자동 선택 모드 및 브리지 경유 업데이트 확인

## v0.3.0 (kirok-bridge v0.4.1)
- 멀티 전사 엔진 3종 지원(Google Gemini · MAI-Transcribe 2.5 · PC 로컬 Cohere) 및 비교 안내 UI
