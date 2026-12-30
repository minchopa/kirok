# Performance results (60-minute sample, test tablet)

Method and definitions: [README.md](README.md). Raw data per run: `raw/<label>/`, kept in the development
repository only; the public source mirror carries this file, README.md and `scripts/perf-run.sh`/`perf-summary.py`. Device: Alldocube iPlay60 mini Pro
(Android 14, MediaTek, 8 cores, 8 GB). Sample: `long60.m4a` (60 min Korean, single speaker), SenseVoice, diarization on.

## Before/after

`M0` is the perf build before any change. `final` is K1-K4 with 100 ms VAD chunks (see K3) and 2 diarization threads.
The 60-minute runs predate K5 (the embedder swap does not touch transcription or diarization code); the build after
K5 ran the 120-minute sample. The `final` transcript is byte-identical to M0 (same `textSha` and `timingSha`, 5087 words).

| metric | first check (debug build) | M0 baseline (perf build) | final (perf build) |
|---|---|---|---|
| result | diarization OOM | `diarized=false` (OOM) | `diarized=true`, 0 OOM |
| total job time | 19m58s | 16m18s | 35m21s (ETA shown before start: 35 min) |
| transcription pass | 13.0 min | 11m37s | 11m19s |
| diarization | 6.9 min re-decode, then OOM | 4m41s re-decode, then OOM | 24m02s (2 threads), no re-decode |
| app CPU (transcribe / diar) | about 1530s total | 1286s (1003s / 283s) | 3792s (990s / 2803s) |
| media.swcodec CPU (transcribe / diar) | - | 351s (200s / 150s) | 188s (187s / 0s) |
| MediaCodec decodes | 2 | 2 | 1 |
| RSS max, transcription | 602MB | 493MB | 488MB |
| RSS max, diarization | - | 454MB (died) | 1075MB |
| native heap alloc max, transcription | - | 307MB | 307MB |
| native heap alloc max, diarization | - | 21MB (died) | 611MB |
| Java heap alloc max | - | 222MB (230MB array, OOM at the 256MB limit) | 224MB (220MB sample array, limit 512MB with largeHeap) |
| checkpoint bytes written | 227MB process writes | 214.3MB | 0.33MB (final checkpoint file 0.33MB) |
| Kotlin share, transcription (simpleperf) | - | 2.9% | 1.7% |
| decode cost / transcription CPU | - | 22.2% (up to 24.6%) | 21.5% (up to 22.9%) |

Notes:

- The `transcribe` RSS/native maxima in `raw/*/summary.md` read 533MB native / 934MB RSS for K1 and later runs. That is
  the last 10 s sample of the transcription phase, taken after diarization had already started (the phase is split
  at the `transcribe_end` marker, the sampler labels by the previous marker). Without that sample the transcription
  maxima are the values in the table.
- Diarization memory is new cost, not a regression: M0 never reached diarization. It is the 220MB sample array plus
  sherpa's pyannote/CAM++ working set (native up to 611MB). RSS 1075MB is about 13% of this 8GB device.
- Temperature: not measurable. Thermal zones are not readable from the shell and the battery temperature reads a
  constant 24.0°C on this device, so no throttling statement can be made from these runs.
- Process write bytes (`/proc/<pid>/io`) are not readable for the non-debuggable perf build; checkpoint bytes are
  counted by the store instead.
- Not measured (optional in the spec): 12-hour standby drain and a 30-minute live recording.

## Per stage

| stage | status | evidence |
|---|---|---|
| M0 perf build + `scripts/perf-run.sh` | done | `raw/m0-baseline` |
| K1 single decode, PCM spool, largeHeap, skip reason, PCM-only resume | done | `raw/k1`, `raw/final`, `raw/k1-pcm-rebuild-markers.txt`, 120-min run below |
| K2 JSONL v2 checkpoints | done | 214.3MB → 0.33MB written; force-stop resume `raw/k2-resume-markers.txt` |
| K3 array resampler, no 100 ms copy | done; 500 ms chunks reverted | `raw/k3-500ms` (rejected run), `raw/final` |
| K4 thread sweep, ETA, charge-only option | done | `raw/k4-bench-markers.txt`, ETA 35 min vs 35m21s actual |
| K5 sherpa embedder (gated) | gate passed, swapped | `raw/k5-parity.txt` |
| K6 per-ABI GitHub APKs | done (debug-signed check, see K6) | below |
| R1 Rust decode core | accuracy vs references passed; merge prepared, not merged | `raw/r1-*`, R1 below |

### K1

- 60 min: `diarized=true`, no OutOfMemoryError, the codec process does no work during diarization (single decode),
  Java heap max 224MB of 512MB. Diarization time: 35m36s at 1 thread (`raw/k1`), 24m02s at 2 threads (`raw/final`).
- PCM-only resume (`raw/k1-pcm-rebuild-markers.txt`): force-stop during diarization, spool deleted (`PerfActivity -a
  dropspool`), then the queue restarted. The job resumed with `passComplete=true` (no re-transcription), rebuilt the
  PCM in 218 s (`pcm|rebuilt=57694208`) and went on to diarization.
- 120 min (`long60` twice, 2h00m12s): see the K1 120-minute run section.

### K2

- Bytes written during the 60-minute job: 214.3MB (v1 full rewrite per segment) → 0.33MB, equal to the final file
  (criterion: at most 2x the final file).
- Force-stop resume (`raw/k2-resume-markers.txt`, diarization off): stopped 4 min in, restarted with
  `resumeFromMs=1642092`, finished with the same `textSha=1f8b363553ddba6b` / `timingSha=4ba845d484f3597e` as an
  uninterrupted run. v1 `.json` checkpoints still load (unit test `SttCheckpointTest`).

### K3

- `MonoResampler` works on arrays; the old ShortBuffer path is kept as the reference in `MonoResamplerTest`, which
  checks sample identity at 8-96 kHz, 1/2/6 channels and ragged buffers. Full decoder chunks are passed without a copy.
- 500 ms VAD chunks were tried (`raw/k3-500ms`) and reverted: sherpa's VAD segments differently with a larger
  `acceptWaveform` chunk, and the 60-minute transcript changed (3933 instead of 5087 words, different text). The
  decoder and VAD stay at 1600 samples (100 ms). Commit `1b25686` describes 500 ms chunks; `a9a03a6` reverts that part.
- Kotlin share of the transcription pass: 2.9% (M0) → 1.7% (final), below M0 as required.

### K4

Diarization of the 60-minute sample, sample decoded once beforehand (`PerfBenchWorker`):

| threads | wall | CPU | RTF |
|---|---|---|---|
| 1 | 35m36s | 2049s | 0.59 (pipeline run `raw/k1`) |
| 2 | 23m40s | 2790s | 0.394 |
| 4 | 29m49s | 6897s | 0.496 |

4 threads are slower than 2 on this device (big.LITTLE scheduling and memory bandwidth), so the default is 2
(`DiarizationRules.DEFAULT_THREADS`). The ETA uses RTF 0.40 for diarization plus the model's transcription RTF
(SenseVoice 0.19), both calibrated on this sample and this tablet, so the ±30% check below is not an independent
test; other devices and audio will differ. Shown before start: "약 35분 예상 (화자 분리 포함)"; actual 35m21s (within ±30%). The new setting
"긴 녹음 화자 분리는 충전 중에만" (30 min and longer) defers diarization until charging after the transcription pass. It is covered by unit tests
(`DiarizationMemoryTest.waitForCharge`) and reuses the existing `requiresCharging` kick worker; it was not run end to end
on the tablet.

### K5

Gate (`raw/k5-parity.txt`): the old ORT + `Fbank.kt` embedder against sherpa `SpeakerEmbeddingExtractor` on CAM++,
on the test tablet. 28 inputs: the synthetic test signal, 14 single-speaker FLEURS clips (one per language, 16 kHz mono)
and 13 recordings already on the test device (`files/g1/samples`: mic0-4, call1-3, long, two/three speakers;
`files/e2e`: diar2, diar3). Worst cosine 1.000000 at 6 decimals (threshold 0.999), so the embedder was swapped.
The spec mentions 14 device samples; no such set was found, so the FLEURS clips and the 13 device recordings were used.

The parity test ran from the pre-swap tree (both embedders in one APK); it was not committed because the ORT side no
longer exists. The parity gate itself covered CAM++ (the default model).

After the swap: `onnxruntime-android` and `Fbank.kt` are removed, embedding tests run on the device
(`VoiceEmbedderGoldenTest`). All three selectable models (settings → voice model) match the Python golden vectors
with the sherpa embedder: CAM++ (192-d), WeSpeaker ResNet34-LM (256-d), ERes2Net-Base (512-d), cosine 1.000000 each
(the other two models were downloaded with their pinned SHA-256, placed on the tablet for the test and removed). APK native libraries: −36.3MB (arm64) and
−25.8MB (armeabi-v7a) of `libonnxruntime.so`.

### K6

`scripts/build-github-apks.sh` builds `-Pkirok.abiSplit=true assembleGithubRelease` and writes
`dist/github/<version>/` with `SHA256SUMS`. The arm64 APK keeps the legacy name `kirok-<v>-github-release.apk` (older
app versions pick it), the 32-bit one is `kirok-<v>-github-release-armeabi-v7a.apk`; `UpdateChecker` picks by
`Build.SUPPORTED_ABIS`. The Play AAB is unchanged (both ABIs, `bundlePlayRelease` checked).

The release signing variables (`KIROK_STORE_FILE` etc.) are not on this machine, so the split was checked with the
perf build type (same splits, debug key): both APKs pass `apksigner verify`.

| APK (perf build, R8) | before K5 | after K5 |
|---|---|---|
| arm64-v8a | 72.3MB | 35.7MB (limit 40MB) |
| armeabi-v7a | 53.3MB | 27.2MB |

The arm64 split (after K5) was installed over the existing app on the tablet (data kept) and transcribed the
120-minute sample (next section).

### K1 120-minute run

`raw/k6-long120`, arm64 split APK after K5, `long120.m4a` (`long60` twice, 2h00m12s):

- Precheck skipped diarization before the transcription pass (`diar_skip|reason=TOO_LONG|at=precheck`): the 120-minute
  sample array would need more than the 512MB heap allows (limit about 109 min on this device).
- Transcription finished: 10175 words, 22m42s, app CPU 1929s, media.swcodec 379s, RSS max 478MB, native max 306MB,
  Java heap 7MB, 0 OutOfMemoryError, checkpoint bytes written 0.67MB = final file.
- The detail screen (전사문 tab, UI dump) shows: "녹음이 너무 길어 화자 분리를 건너뛰었습니다 (이 폰은 약 109분까지) · 발화
  메뉴에서 화자를 지정할 수 있습니다".

## R1: Rust decode core

R1 branch (`kirok-rust-decode-r1`). `android/rust/kirok-audio` (symphonia 0.5, MPL-2.0) decodes AAC-LC,
MP3, WAV and FLAC from a file descriptor into the same 16 kHz mono 1600-sample chunks as the MediaCodec path
(int16 quantisation, the same box resampler as `MonoResampler`, MP4 edit-list encoder delay dropped). Everything
else (AMR, HE-AAC/HE-AACv2, Opus, AAC-LC with a 22.05/24 kHz core that may carry implicit SBR, unreadable files, a
missing .so) goes to the old MediaCodec path. Runs: diarization off (the transcription pass is what the decoder
changes; with diarization on, the decoder is used once and diarization is 2/3 of the job).

| metric | stage 1 `final` (transcription pass) | `r1-mediacodec` (same build, MediaCodec forced) | `r1-rust` | `r1-rust-2` |
|---|---|---|---|---|
| transcription pass | 11m19s | 11m14s | 5m22s | 5m22s |
| app CPU | 990s | 952s | 592s | 589s |
| media.swcodec CPU | 187s | 188s | 0s | 0s |
| app + codec CPU | 1177s | 1140s | 592s | 589s |
| app cpu-cycles (simpleperf event count) | - | 1.420e12 | 1.245e12 | 1.247e12 |
| sherpa/onnx share of app samples | - | 86.3% | 94.8% | 94.7% |
| Rust decode core (libkirok_audio) | - | 0 | 0.6% (3s) | 0.6% (3s) |
| RSS max / native heap max | 488MB / 307MB | 483MB / 308MB | 467MB / 302MB | 468MB / 302MB |
| words / textSha | 5087 / `1f8b363553ddba6b` | 5087 / `1f8b363553ddba6b` | 5135 / `9feb4928425be1ab` | 5135 / `9feb4928425be1ab` |

Decode alone (`PerfActivity -a diarbench --es mode decode --es decoders mediacodec,rust`, `raw/r1-quality/decbench-markers.txt`), 60 min, 2 runs
each: MediaCodec 205s / 232s wall, app CPU 216s / 246s plus media.swcodec 125s / 141s; Rust 1.6s wall, 1.6s CPU,
no codec process. Both are deterministic (same PCM hash every run).

Criteria:

| criterion | result | verdict |
|---|---|---|
| transcript identical or WER difference ≤0.5%p | not identical; see below | fail |
| app + media.swcodec CPU −10% vs stage 1 | 1177s → 592s / 589s (−50%); vs the fresh MediaCodec run 1140s → −48%. Library before the ≤24 kHz rule (merge preparation below): with the final library this 16 kHz file falls back to MediaCodec, and the CPU evidence is the 48 kHz run there | pass |
| AMR, HE-AAC, Opus fall back | `RustDecodeFallbackTest` on the tablet: 6/6 (AMR-NB, HE-AAC, HE-AACv2, Opus probe 0 and decode through MediaCodec; AAC-LC, WAV probe 1; junk refused) | pass |
| .so growth ≤2MB per ABI | arm64-v8a 1.68MB, armeabi-v7a 1.43MB (new files, nothing else changed) | pass |

Transcript. The recognizer is deterministic (MediaCodec textSha is the same in M0, `final` and `r1-mediacodec`), so
the whole change comes from the PCM. There is no ground-truth text for the sample. `long60.m4a` is one 47-character
sentence looped about 193 times, so `raw/r1-quality/compare.py` splits each transcript into the 192 full loop windows
and scores them against the most frequent window text (and against the same sentence with 열어요 for 열려요):

| | MediaCodec | Rust | Rust − MediaCodec (95% bootstrap CI) |
|---|---|---|---|
| WER vs majority window | 15.80% | 18.33% | +2.53%p (1.64 to 3.38) |
| CER vs majority window | 7.24% | 8.10% | +0.86%p (0.49 to 1.22) |
| CER vs sentence with 열어요 | 8.27% | 9.24% | +0.98%p (0.61 to 1.34) |
| windows exactly equal to the majority | 13 | 9 | |
| word edit distance between the two transcripts | | | 10.4% of 5087 words |

So the transcript criterion fails on this sample by every measure computed. The Rust PCM is not the less accurate
decode: against ffmpeg's AAC decoder it is 72 dB SNR, MediaCodec is 44.6 dB, and MediaCodec's difference sits above
3 kHz at equal band energy (`raw/r1-quality/pcm-compare.txt`). This sample is narrow (one synthetic-sounding sentence,
22 kb/s); whether the gap holds on varied speech needs recordings with a real transcript.

CPU. The decode cost that goes away is about 250s (media.swcodec 188s plus 65s of MediaCodec_loop/HwBinder threads),
but the sum fell 548s (1140s → 592s), about 295s more than that; app CPU alone fell 360s (952s → 592s), of which
65s were the decode threads. App cpu-cycles fell only 12% (1.420e12 → 1.245e12) and the sherpa/onnx
cycles are about the same (1.23e12 → 1.18e12): app threads averaged about 1.55 GHz per CPU-second with MediaCodec feeding them and
about 2.08 GHz with the Rust core. That is consistent with the scheduler keeping the decode-wait-infer thread on
slower cores or lower clocks; it was not traced further. Measured CPU time and wall
time (11m14s → 5m22s) both halved; the decode-attributable share is about 22% of 1140s.

The transcript criterion as first written failed on `long60.m4a`. Rebuild without the core with
`-Pkirok.rust=false`.

### R1 accuracy against reference transcripts

The approved follow-up replaced "same transcript" with accuracy against references. Pass rule: Rust CER no more
than 0.3%p worse than MediaCodec, and not significantly worse.

Data. 260 utterances, 47.9 min, from two public Korean sets. The audio is not committed.
- FLEURS `ko_kr` test (google/fleurs, CC BY 4.0): 130 utterances, one recording per sentence, 65 male and 65 female
  speakers' recordings.
- Zeroth-Korean test (OpenSLR 40, CC BY 4.0, from the Hugging Face mirror `Bingsu/zeroth-korean`): 130 utterances.
  The mirror has no speaker IDs, so the speaker mix comes from random sampling.

Each utterance was encoded with ffmpeg. Even-numbered ones are AAC-LC 44.1 kHz mono at 96 kb/s, odd-numbered ones
AAC-LC 48 kHz stereo at 128 kb/s, and every fourth one is also MP3 44.1 kHz mono at 128 kb/s: 325 files in all.
Each file was transcribed on the tablet with both decoders through the real `OnDeviceEngine` (SenseVoice,
diarization off). That is `PerfActivity -a diarbench --es mode asr`, files in `<external files>/perf-in/asr`, with
MediaCodec and Rust alternating per file. Logcat shows 325 `kind=rust` and 325 `kind=mediacodec` decodes. Rust probe
was 1 for every file.

Scoring (`raw/r1-accuracy/score.py`). Reference and hypothesis are normalised the same way: NFKC, lower case, digit
runs read as Sino-Korean numbers, % as 퍼센트, punctuation to spaces. CER ignores spaces; WER splits on them. The CI is
a paired bootstrap over utterances (10,000 resamples; an utterance's m4a and mp3 move together). The sign test is
exact and two-sided on per-file edit counts.

| subset | files | CER MediaCodec | CER Rust | ΔCER (95% CI) | files Rust worse/better, sign test | WER MediaCodec | WER Rust | ΔWER (95% CI) |
|---|---|---|---|---|---|---|---|---|
| all | 325 | 6.97% | 6.88% | −0.09%p (−0.36 to +0.23) | 39/47, p=0.45 | 20.65% | 19.56% | −1.10%p (−2.03 to −0.26) |
| FLEURS | 161 | 9.85% | 9.72% | −0.13%p (−0.58 to +0.42) | 25/31, p=0.50 | 26.86% | 25.22% | −1.64%p |
| Zeroth | 164 | 3.77% | 3.72% | −0.04%p (−0.31 to +0.22) | 14/16, p=0.86 | 13.84% | 13.34% | −0.50%p |
| AAC-LC 44.1k mono | 130 | 7.25% | 7.24% | −0.02%p (−0.37 to +0.32) | 17/15, p=0.86 | 22.33% | 20.59% | −1.74%p |
| AAC-LC 48k stereo | 130 | 7.04% | 6.82% | −0.22%p (−0.79 to +0.46) | 14/26, p=0.08 | 20.23% | 19.78% | −0.45%p |
| MP3 44.1k mono | 65 | 6.26% | 6.30% | +0.03%p (−0.33 to +0.38) | 8/6, p=0.79 | 18.16% | 17.08% | −1.09%p |

208 of 325 files gave the same text with both decoders. Verdict: pass. Rust CER is 0.09%p lower, the upper end of
the CI (+0.23%p) is inside the 0.3%p margin, and the sign test finds no difference (p=0.45). WER is 1.10%p lower with
Rust, and that difference is significant. The criterion is CER; WER here is sensitive to SenseVoice's word spacing.
The `long60.m4a` gap above was one 47-character sentence repeated; it did not carry over to varied speech. Raw:
`raw/r1-accuracy/` (scripts, per-file edit counts, score output; no audio or transcript text).

### R1 merge preparation

Implicit SBR. Implicitly signalled HE-AAC (v1 or v2) looks like plain AAC-LC at its core rate in the container, and
symphonia has no SBR. A first version sent all AAC-LC at 24 kHz or less to MediaCodec. That missed nothing at
those rates, but it also took plain 16 kHz files such as `long60.m4a` off the Rust path. The final rule:
- An LC config with an explicit SBR sync extension (0x2b7, sbrPresentFlag) is refused by the Rust probe at every
  rate.
- For every AAC file the Rust probe accepts, `AudioStreamDecoder` first feeds up to 16 frames to the platform AAC
  decoder. If its output sample rate after 3 decoded buffers differs from the container's, the stream carries SBR,
  and MediaCodec decodes the file. The same goes if the check itself fails. The check costs about 0.1 s per AAC
  file (`decoder` marker 0.1 s after `decbench_start`).
- `RustDecodeFallbackTest` builds implicitly signalled files on the device: HE-AAC v1 (44.1 kHz stereo) and HE-AAC
  v2 (44.1 kHz, PS), muxed with a plain LC config at the 22.05 kHz core rate. The Rust probe accepts both (probe 1)
  and both decode through MediaCodec. Plain AAC-LC 16 kHz uses the Rust core. 9/9 on the tablet.
- `long60.m4a` is back on the Rust path with the same PCM hash as before (`5d203922cea8ee7a`,
  `raw/r1-accuracy/long60-16k-rust-markers.txt`). The 325 accuracy files decode byte-identically on the host.

Mid-stream errors. The Rust core no longer skips a packet it cannot decode; a corrupt packet is an error. Before the
first sample that means MediaCodec decodes the file, as before. After it, `AudioStreamDecoder` logs the Rust error
(`KirokDecode`, with the decoder's own message) and throws `RustDecodeException`. `OnDeviceEngine` then logs it,
writes a fresh checkpoint, deletes the partial PCM spool and runs the pass once more with MediaCodec only. A failure
in that second run fails the job as before; the spool-only rebuild after a resume does the same once.
`RustDecodeRecoveryTest` encodes the 63 s test clip as AAC-LC 48 kHz mono and damages it in two ways:
- 4 KB of the audio data overwritten. Rust fails after 504,000 samples with "ics reserved bit set".
- 8 KB cut out of the middle of the audio data. Rust fails after 504,000 samples with "invalid band type"; this case
  also runs diarization.

Both jobs succeed with exactly the transcript, word timing and speakers of a job that used MediaCodec from the
start: 2/2 on the tablet. A job stopped during the MediaCodec retry and resumed later starts with the Rust core
again (the retry choice is not stored in the checkpoint); if that fails mid-stream, it starts over once more.

CPU on a 48 kHz file. `long60-48k.m4a` is the same 60 minutes, decoded with ffmpeg and re-encoded as AAC-LC 48 kHz
stereo at 128 kb/s. The app's own recorder writes AAC-LC 48 kHz mono at 64 kb/s (`recorder/Adts.kt`).
Transcription pass, diarization off, one run each:

| metric | `r1b-48k-mediacodec` | `r1b-48k-rust` | `r1c-48k-rust` (final library) |
|---|---|---|---|
| transcription pass | 21m17s | 5m28s | 5m09s |
| app CPU | 1519s | 592s | 560s |
| media.swcodec CPU | 539s | 0s | 0s |
| app + codec CPU | 2058s | 592s (−71%) | 560s (−73%) |
| MediaCodec_loop + HwBinder threads | 245s | 0 | 0 |
| Rust decode core | - | 9s (1.6%) | 9s (1.6%) |
| app cpu-cycles | 1.818e12 | 1.249e12 (−31%) | - |
| RSS max / native heap max | 480MB / 308MB | 470MB / 303MB | - |
| words / textSha | 5027 | 5074 / `5e3e63de5ddd900f` | 5074 / `5e3e63de5ddd900f` |

At 48 kHz stereo the MediaCodec path costs far more than at 16 kHz mono: the codec process works three times as long
and the app copies and resamples six times the samples. The Rust path costs the same as for the 16 kHz file.

Other merge checks:
- The cargo-ndk API level (`-P 33`) equals `minSdk` 33.
- `.so` sizes of the final build: arm64-v8a 1,691,696 bytes, armeabi-v7a 1,433,696 bytes.
- `-Pkirok.rust=false` builds an APK without the library (checked with `unzip -l`).
- Unit tests: github 600/0, play 590/0. cargo test and `tools/format_check.py` pass (AAC-LC 8 to 48 kHz decoded).

Status when written: ready to merge.


## On-device Korean models: TinyASR, SenseVoice, Nemotron 3.5 (2026-12-30)

Same tablet, in the app itself (debug build with the perf activity, `--es mode asr --es model <id>`), a fresh process
per model, 2 threads, app VAD (Silero v4). Public read speech with reference text: FLEURS ko and Zeroth-Korean test
utterances joined into files; `tel8k` is FLEURS at 8 kHz with a phone band, the noise files have pink noise or babble
at 5 dB. CER is on letters without spaces and punctuation; digits and spelled-out numbers both count as right.

| CER % | length | TinyASR | SenseVoice | Nemotron 3.5 |
|---|---|---|---|---|
| clean, FLEURS | 11.5 min | 8.55 | 11.97 | 16.72 |
| clean, Zeroth | 8.3 min | 4.39 | 5.64 | 14.22 |
| phone, 8 kHz | 9.3 min | 6.86 | 10.10 | 20.57 |
| pink noise 5 dB | 7.1 min | 20.56 | 24.24 | 31.93 |
| babble 5 dB | 8.0 min | 30.85 | 29.24 | 39.10 |
| one long file | 36.1 min | 7.59 | 8.04 | 15.84 |
| all | 80.3 min | 10.59 | 11.92 | 19.91 |
| processing time / audio time | | 0.093 | 0.072 | 0.320 |
| peak memory, whole process | | 331 MB | 592 MB | 968 MB |
| download | | 38 MB | 1,048 MB | 475 MB |

- The noise numbers are high for every model because the shared VAD leaves out part of the noisy speech.
- TinyASR runs on the segments the VAD cuts. Fed the long file as one stream it left out whole sentences (CER 9.43 on
  the PC), so the app does not use it that way. A stretch of 2.5 s or more without words is read once more with a
  short lead of silence (CER 8.28 to 7.63 on the PC).
- Added to the APK: 655,688 bytes for arm64-v8a, 328 bytes for armeabi-v7a (unsigned release builds). The crate does
  not build for 32-bit ARM, so the model is not offered there.
- Not measured: real conversations and calls. All of this is read speech.

## Verdict numbers

- Kotlin share of the transcription pass: 1.7% (M0 2.9%). Far below 25%, so moving Kotlin code to Rust is not worth
  it for speed; sherpa/ONNX inference is 86% of the samples.
- Decode cost ratio: 21.5% of transcription CPU (up to 22.9% counting all Kotlin samples as decode), M0 22.2%. It is
  mostly the software AAC decoder in `media.swcodec` (187s of 990s + 187s). That is above 15%, so the Rust decode
  core (R1) is a candidate, with the caveat that most of the cost sits in the platform codec process rather than in
  app code; R1 only pays if it replaces MediaCodec with an in-process decoder that is cheaper than c2.android.aac.

## Remaining issues

- Diarization peak memory (RSS 1075MB, native 611MB) on a 60-minute recording. Streaming the samples into sherpa
  instead of one array would need a sherpa API change.
- Diarization is 2/3 of the job time (24 min for 60 min audio). Thread count beyond 2 does not help on this device.
- The longest diarizable recording on a 512MB heap is about 109 minutes (`DiarizationRules.maxMinutes`).
- K6 used debug signing; the release-signed per-ABI APKs were built for v0.7.0.
- 32-bit-only devices on a version before the split will be offered the legacy-named (now arm64-only) APK by their
  updater and cannot install it; they need to download the armeabi-v7a APK once by hand (`android/README.md`).
