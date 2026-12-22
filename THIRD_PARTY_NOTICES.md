# Third-Party Notices — Kirok (키록)

This notice applies to Kirok v0.10.1 (Android app 0.10.1, PC bridge 0.7.2).

Kirok includes or supports the following third-party components for its on-device transcription and optional local voice fingerprint features. No model files are bundled in the APK or repository; they are downloaded on demand with pinned SHA-256 checksums.

## sherpa-onnx (Apache-2.0)

- Component: `sherpa-onnx-static-link-onnxruntime-2.0.4.aar` (bundled in `android/app/libs/`, SHA-256 verified at build time)
- Project: https://github.com/k2-fsa/sherpa-onnx
- License: Apache License 2.0 — https://www.apache.org/licenses/LICENSE-2.0

## Symphonia (MPL-2.0)

- Component: `symphonia` 0.5.4 with `symphonia-core`, `symphonia-metadata`, `symphonia-codec-aac`, `symphonia-codec-pcm`, `symphonia-bundle-mp3`, `symphonia-bundle-flac`, `symphonia-format-isomp4`, `symphonia-format-riff` and `symphonia-utils-xiph` 0.5.5, compiled unmodified into `libkirok_audio.so` (the Rust audio decode core in `android/rust/kirok-audio`, used for AAC-LC, MP3, WAV and FLAC files)
- Project: https://github.com/pdeljanov/Symphonia
- License: Mozilla Public License 2.0 — https://mozilla.org/MPL/2.0/
- Source: the unmodified MPL-covered source is available from the project above and from crates.io at the versions pinned in `android/rust/kirok-audio/Cargo.lock`. Kirok's own code that links it stays under Kirok's license (MPL-2.0 is file-level copyleft).

## Rust crates linked into libkirok_audio.so

- `jni` 0.21.1, `jni-sys`, `cesu8`, `combine`, `bytes`, `memchr`, `log`, `thiserror`, `cfg-if`, `libc`, `lazy_static`, `arrayvec`, `bitflags`, `bytemuck`, `encoding_rs`, `extended`, `simdutf8`, `scopeguard`
- Licenses: MIT and/or Apache-2.0 (each crate's choice; `memchr` also Unlicense, `bytemuck` also Zlib, `encoding_rs` also BSD-3-Clause for its index data). Exact versions are pinned in `android/rust/kirok-audio/Cargo.lock`.

## Google Play services Auth (Google APIs Terms / Android SDK License)

- Component: `com.google.android.gms:play-services-auth` (Google Drive backup authorization via `AuthorizationClient`)
- Project: https://developers.google.com/android/guides/setup
- License: Google APIs Terms of Service / Android Software Development Kit License Agreement (proprietary Google Play services library)

## Apache Commons Compress (Apache-2.0)

- Component: `org.apache.commons:commons-compress` (safe tar.bz2 extraction of downloaded model archives)
- Project: https://commons.apache.org/proper/commons-compress/
- License: Apache License 2.0 — https://www.apache.org/licenses/LICENSE-2.0

## On-device transcription models (downloaded on demand, not bundled)

Downloaded from the upstream [k2-fsa/sherpa-onnx releases](https://github.com/k2-fsa/sherpa-onnx/releases) with pinned SHA-256 and size checks. The app catalog (`android/app/src/main/assets/stt-catalog.json`) records the exact URL, checksum, license and attribution for each.

- **SenseVoice Small (2024-07-17 build)**, exported by sherpa-onnx from FunAudioLLM/SenseVoiceSmall (Alibaba Group): model weights under the FunASR Model Open Source License Agreement v1.1 — https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE (the SenseVoice and FunASR source code repositories are MIT; that license does not cover the weights). Attribution: FunAudioLLM/SenseVoiceSmall / FunASR (Alibaba Group). Offered in the GitHub release build only; the Google Play build does not list this model (its default on-device model is Nemotron 3.5).
- **Whisper Tiny** (OpenAI; ONNX export by sherpa-onnx): Apache-2.0 per the Hugging Face model card (https://huggingface.co/openai/whisper-tiny); the upstream OpenAI Whisper repository (https://github.com/openai/whisper) is MIT.
- **Whisper Large v3 Turbo** (OpenAI; ONNX export by sherpa-onnx): MIT per the Hugging Face model card (https://huggingface.co/openai/whisper-large-v3-turbo) and the upstream OpenAI Whisper repository (https://github.com/openai/whisper, MIT).
- **Nemotron 3.5 ASR Streaming 0.6B** (NVIDIA; ONNX export by sherpa-onnx): OpenMDW-1.1 (https://openmdw.ai/license/1-1/). Attribution: NVIDIA Nemotron 3.5 ASR Streaming 0.6B.
- **Parakeet TDT 0.6B v2 / v3** (NVIDIA; ONNX export by sherpa-onnx): CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/). Attribution: NVIDIA parakeet-tdt-0.6b-v2 / v3. NVIDIA does not endorse this app. v3 is hidden pending sherpa-onnx issue #4509.
- **Parakeet Unified EN 0.6B** (NVIDIA; ONNX export by sherpa-onnx): NVIDIA Open Model License (https://www.nvidia.com/en-us/agreements/enterprise-software/nvidia-open-model-license/). The downloaded archive includes the required notice files (`privacy.md`, `safety.md`, `bias.md`, `explainability.md`). NVIDIA does not endorse this app.
- **Silero VAD** (snakers4/silero-vad): MIT (https://github.com/snakers4/silero-vad/blob/master/LICENSE).
- **pyannote segmentation 3.0** (CNRS / pyannote): MIT (https://huggingface.co/pyannote/segmentation-3.0).
- **3D-Speaker CAM++** (Alibaba DAMO Academy / ModelScope): Apache-2.0 (https://www.modelscope.cn/models/iic/speech_campplus_sv_zh-cn_16k-common). Used both for speaker diarization and the local voice fingerprint feature.

## ONNX Runtime

- Component: ONNX Runtime, statically linked inside the sherpa-onnx AAR above (the separate `onnxruntime-android` dependency was removed)
- Project: https://github.com/microsoft/onnxruntime
- License: MIT

```text
MIT License

Copyright (c) Microsoft Corporation. All rights reserved.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## 3D-Speaker models (Apache-2.0)

- Project: [modelscope/3D-Speaker](https://github.com/modelscope/3D-Speaker) — Apache License 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
- Model cards:
  - CAM++ zh-cn 16k common: [iic/speech_campplus_sv_zh-cn_16k-common](https://www.modelscope.cn/models/iic/speech_campplus_sv_zh-cn_16k-common) — license: Apache License 2.0
  - ERes2Net-Base 200k zh-cn 16k common: [iic/speech_eres2net_base_200k_sv_zh-cn_16k-common](https://www.modelscope.cn/models/iic/speech_eres2net_base_200k_sv_zh-cn_16k-common) — license: Apache License 2.0
- ONNX distributions used by the app are hosted in the [k2-fsa/sherpa-onnx speaker-recognition-models release](https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-recongition-models).

```text
Copyright 2021-2024 Alibaba DAMO Academy / ModelScope 3D-Speaker contributors

Licensed under the Apache License, Version 2.0 (the "License");
you may not use these files except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

## WeSpeaker VoxCeleb ResNet34-LM (CC BY 4.0)

- Model: `Wespeaker/wespeaker-voxceleb-resnet34-LM`
- Source: [Hugging Face model card](https://huggingface.co/Wespeaker/wespeaker-voxceleb-resnet34-LM), [wenet-e2e/wespeaker](https://github.com/wenet-e2e/wespeaker) (Apache-2.0 repository; this model card is licensed CC BY 4.0)
- Trained on VoxCeleb2 Dev (5,994 speakers)
- License: Creative Commons Attribution 4.0 International (CC BY 4.0) — https://creativecommons.org/licenses/by/4.0/
- Attribution: WeSpeaker project (wenet-e2e/wespeaker), ResNet34-LM r-vector model, via Hugging Face `Wespeaker/wespeaker-voxceleb-resnet34-LM`. Changes: ONNX export metadata/distribution by sherpa-onnx; no modifications by Kirok.
