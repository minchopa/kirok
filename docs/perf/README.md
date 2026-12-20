# On-device transcription performance harness

Measures one on-device transcription job (60-minute Korean sample `files/e2e/long60.m4a`, SenseVoice, diarization on)
on the test tablet (Alldocube iPlay60 mini Pro, Android 14, MediaTek, 8 cores, 8 GB). Results: [RESULTS.md](RESULTS.md).

## Build

The `perf` build type is the release build (R8 minify + resource shrinking, not debuggable) plus
`<profileable android:shell="true"/>` and an invisible trigger activity, both only in `src/perf`. It reuses the
`.debug` application id and the debug signing key, so it installs over the test device's debug app and keeps its
downloaded models and samples (`run-as` stops working while it is installed; reinstall the debug build to get it back).

```sh
cd android
./gradlew --no-daemon assembleGithubPerf
adb install -r app/build/outputs/apk/github/perf/app-github-perf.apk
```

`BuildConfig.PERF_LOG` is true only in this build type; `PerfLog.mark` writes phase markers (`KirokPerf` tag) that
the script reads. In every other build the calls are no-ops.

## Run

```sh
scripts/perf-run.sh <label> [name=long60.m4a] [durationMs=3605800] [diarize=true] [decoder=auto]
```

`decoder=mediacodec` forces the old MediaCodec path (`AudioStreamDecoder.forceMediaCodec`); `auto` uses the Rust
decode core (`libkirok_audio`) for the formats it supports and falls back to MediaCodec for the rest. The decoder
that ran is in logcat as `decoder|kind=rust` or `decoder|kind=mediacodec`.

What it does:

1. Compiles the app with `cmd package compile -m speed -f` (same AOT state every run, so the ART/JIT share is
   comparable), force-stops it, sets `dumpsys battery unplug` (reset with `dumpsys battery reset` on exit, also on
   error), clears logcat.
2. Starts the trigger activity (`am start ... PerfActivity -a queue`), which sets the on-device engine, diarization on,
   automatic speaker count, charge-only off, and queues the sample through the real `TranscribeWorker`.
   A static broadcast receiver does not work: this device's vendor policy refuses to start a process for it.
3. Every 10 s: utime+stime of the app process and of the three codec processes (`media.swcodec`, `media.codec`,
   `android.hardware.media.c2@1.2-mediatek`) from `/proc/<pid>/stat`, and `dumpsys meminfo` (TOTAL RSS, Native Heap
   alloc, Dalvik Heap alloc/size), battery temperature.
4. `simpleperf record --app <pkg> -f 100` (no call graphs), one file for the transcription pass and one for
   diarization, split at the `transcribe_end` marker.
5. Writes `docs/perf/raw/<label>/`: `samples.tsv`, `markers.txt`, `sp-<phase>-{dso,comm,comm-dso}.txt` and
   `summary.md` (by `scripts/perf-summary.py`). The full logcat stays local (git-ignored).

`PerfActivity -a dump --es name long60.m4a` writes the stored transcript JSON to
`/sdcard/Android/data/<pkg>/files/perf/` to compare transcripts between builds; `job_end` also logs `textSha` and
`timingSha` (word start/end times) for the same purpose.

Other trigger actions (`am start -n <pkg>/io.github.stopthinkingman.kirok.perf.PerfActivity -a <action>`):

- `kick`: restarts the transcription queue (after `am force-stop`, for the checkpoint resume check).
- `dropspool`: deletes the PCM spool files (`cacheDir/stt-pcm`), for the PCM-only rebuild check.
- `import --es name <file>`: copies `<external files>/perf-in/<file>` (pushed with `adb push`) to `files/e2e/`.
- `park --es name <file>`: sets that sample's row to SKIPPED so a later `queue` of another sample runs alone.
- `diarbench --es threads 1,2,4 --ei coolSec 180 --ei repeat 1`: decodes the sample once, then times diarization per
  thread count (`PERF|bench|...` markers).

## Definitions

- Job time: `job_start` → `job_end` markers (elapsedRealtime), inside `OnDeviceEngine.runJob`.
- CPU: utime+stime deltas between the first sample of a phase and the first sample of the next phase (10 s grain).
- Checkpoint bytes: bytes written by `SttCheckpointStore` during the job (counted in the store). Process write bytes
  (`/proc/<pid>/io`) are not readable by the shell for a non-debuggable app, so they are not measured.
- simpleperf buckets (by shared object, `scripts/perf-summary.py`):
  - Kotlin (ART+JIT+app/framework code): `libart*.so`, `[JIT app cache]`, `base.odex`/`.vdex`, `boot*.oat`, `.jar`/`.dex`.
  - sherpa/onnx: `libsherpa-onnx-jni.so`, `libonnxruntime*.so`.
  - media/binder libs: `libstagefright*`, `libsfplugin_ccodec`, `libcodec2*`, `libhidl*`, `libhwbinder`, `libbinder`, `libmedia*`.
  - kernel: `[kernel.kallsyms]`; other native: everything else (mostly `libc.so`, `libm.so`, `libutils.so`).
- Decode cost (transcription pass): app threads `MediaCodec_loop` + `HwBinder:*` (all their samples) + the app decode
  code on the worker thread (the resampler/chunking frames in `base.odex` that `simpleperf report --sort comm,dso,symbol`
  attributes to the decoder; not separable without symbols, see RESULTS.md) + the codec process CPU (`media.swcodec`
  runs `c2.android.aac.decoder` for this sample).

## Not measured

- 12-hour screen-off standby (job runs, wakelocks) and 30-minute recording CPU: not run in this round (time); see
  RESULTS.md.
