# sherpa-onnx without the parts Kirok does not use

`android/app/libs/sherpa-onnx-kirok-2.0.4.aar` is built by the script in this folder. It has the Kotlin/Java classes of the
official AAR, unchanged, and the native library built from the same source without the parts the app never calls.

## Rebuild

```sh
sdkmanager "ndk;27.3.13750724"
android/sherpa/build.sh --work /any/empty/dir     # Linux x86_64 with python3 (venv), git, curl; no root
```

The script writes `out/sherpa-onnx-kirok-2.0.4.aar` in that folder and prints the hashes below. The folder is
not meant to make a difference: two builds of the arm64 library in different folders were the same byte for byte. The
32-bit library and the AAR were built completely only once.

| File | SHA-256 |
| --- | --- |
| `sherpa-onnx-kirok-2.0.4.aar` | `db016f3ad3cbca5e23b9a7962df7fdf429cdd5f3adef420a3567d56189592e08` |
| `jni/arm64-v8a/libsherpa-onnx-jni.so` | `2bb6a3e8dc09644538809da7c25f76a4faa86bb00dd77adb74f321380b2c0934` |
| `jni/armeabi-v7a/libsherpa-onnx-jni.so` | `82040b94cc68943cf50ec4555eb27ee53cf7fb7eeeb764b067ce91d19371f1ac` |

## What goes in

- Source: https://github.com/k2-fsa/sherpa-onnx, tag `v2.0.4`, commit `4d40f91e0ddedf4bc7937aee5a2ca5862785a745`, plus `kirok.patch`.
- ONNX Runtime 1.28.2: the static library sherpa-onnx itself uses, not rebuilt.
- Every download (`downloads.txt`), cmake and ninja (`tools.txt`) by SHA-256.
- Compiler: clang 18 of NDK 27.3.13750724. The official AAR was built with NDK r30.
- CMake options: see `build.sh`. Different from the official build: speech synthesis and websocket off, packed relocations (`relr`).

## What the patch leaves out

- Recognition model types other than SenseVoice, Whisper and NeMo transducer (offline) and NeMo cache-aware transducer (online)
- Rule FSTs, homophone replacement, the OpenFst extensions for Vosk graphs
- TEN VAD, NeMo speaker embedding models
- JNI names of every class but `OfflineRecognizer`, `OfflineStream`, `OnlineRecognizer`, `OnlineStream`,
  `OfflineSpeakerDiarization`, `SpeakerEmbeddingExtractor` and `Vad`; the linker then drops their code (keyword spotting,
  noise reduction, audio tagging, punctuation, language identification and so on)

**A model of another type, or another class of the AAR, does not work with this library.** Asking for a left-out model type
ends the process with a line in logcat; calling a left-out class throws `UnsatisfiedLinkError`. To add one, take it out of
`kirok.patch`, rebuild, and write the new hashes here and in `android/app/build.gradle.kts`.

To go back to the official AAR, revert the commit that added this folder.

## Size and checks (2026-12-25, Android 14 tablet)

| | Official 2.0.4 | This build |
| --- | --- | --- |
| arm64-v8a `.so` | 26,528,000 | 21,064,840 |
| armeabi-v7a `.so` | 18,062,344 | 14,458,192 |

On synthetic speech, against the official AAR, for every catalog model:

- arm64 (short clip, clip without speech; ten minutes for SenseVoice and the speakers): text, word times, speaker segments
  and voice vectors (bit for bit) the same. Five alternating runs of SenseVoice, Whisper Tiny, Nemotron and the speakers:
  median time within 0.4 %, peak memory 0.5 to 1.8 % lower.
- 32-bit (short clip): the same.

ONNX Runtime is about 80 % of what is left; a build of it with only the operators in use is a separate, open question.
