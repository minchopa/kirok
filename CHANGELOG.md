# 업데이트 기록 (Changelog)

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
