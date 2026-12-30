# Third-Party Notices — Kirok (키록)

This notice applies to Kirok v0.17.1 (Android app 0.17.1, PC bridge 0.10.1).

Kirok includes or supports the following third-party components for its on-device transcription and optional local voice fingerprint features. No model files are bundled in the APK or repository; they are downloaded on demand with pinned SHA-256 checksums.

## sherpa-onnx (Apache-2.0)

- Component: `sherpa-onnx-kirok-2.0.4.aar` (bundled in `android/app/libs/`, SHA-256 verified at build time)
- Project: https://github.com/k2-fsa/sherpa-onnx
- License: Apache License 2.0 — https://www.apache.org/licenses/LICENSE-2.0
- **Modified by Kirok**: built from the source of 2.0.4 without the parts the app does not use (speech synthesis, other recognition model types, text-replacement rules and others). The changes are in `android/sherpa/kirok.patch`; the source commit, build options and hashes are in `android/sherpa/README.md`. The Kotlin/Java classes are the unmodified ones of the official AAR.

### Libraries linked into it

- Apache-2.0: [OpenFst](https://github.com/csukuangfj/openfst) 1.8.5, [kaldifst](https://github.com/k2-fsa/kaldifst) 1.9.2, [kaldi-decoder](https://github.com/k2-fsa/kaldi-decoder) 0.6.5, [kaldi-hmm-gmm](https://github.com/csukuangfj/kaldi-hmm-gmm) 1.4.0, [kaldi-native-fbank](https://github.com/csukuangfj/kaldi-native-fbank) 1.23.3, [kaldi_native_io](https://github.com/csukuangfj/kaldi_native_io) 1.23.2, [simple-sentencepiece](https://github.com/pkufool/simple-sentencepiece) 0.7
- Apache-2.0 with LLVM exceptions: libc++, libc++abi and libunwind of the Android NDK
- MPL-2.0: [Eigen](https://gitlab.com/libeigen/eigen) 5.0.1, unmodified — https://mozilla.org/MPL/2.0/ (source: the URL and hash in `android/sherpa/downloads.txt`)
- MIT: [JSON for Modern C++](https://github.com/nlohmann/json) 3.12.0, Copyright (c) 2013-2025 Niels Lohmann (the MIT text is the one under ONNX Runtime below)
- MIT and Unicode data license: [utf8proc](https://github.com/JuliaStrings/utf8proc) 2.12.0
- BSD-3-Clause: [KISS FFT](https://github.com/mborgerding/kissfft)
- BSD-2-Clause: [hclust-cpp](https://github.com/csukuangfj/hclust-cpp) (fastcluster)

KISS FFT:

```text
Copyright (c) 2003-2010 Mark Borgerding . All rights reserved.

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice,
this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
this list of conditions and the following disclaimer in the documentation
and/or other materials provided with the distribution.

3. Neither the name of the copyright holder nor the names of its contributors
may be used to endorse or promote products derived from this software without
specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE
USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

hclust-cpp:

```text
Copyright:
  * fastcluster_dm.cpp & fastcluster_R_dm.cpp:
     © 2011 Daniel Müllner <http://danifold.net>
  * fastcluster.(h|cpp) & demo.cpp & plotresult.r:
     © 2018 Christoph Dalitz <http://www.hsnr.de/ipattern/>
All rights reserved.

Redistribution and use in source and binary forms, with or without modification, are permitted provided that the following conditions are met:

  * Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer.
  * Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the following disclaimer in the documentation and/or other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

utf8proc:

```text
## utf8proc license ##

**utf8proc** is a software package originally developed
by Jan Behrens and the rest of the Public Software Group, who
deserve nearly all of the credit for this library, that is now maintained by the Julia-language developers.  Like the original utf8proc,
whose copyright and license statements are reproduced below, all new
work on the utf8proc library is licensed under the [MIT "expat"
license](http://opensource.org/licenses/MIT):

*Copyright &copy; 2014-2021 by Steven G. Johnson, Jiahao Chen, Tony Kelman, Jonas Fonseca, and other contributors listed in the git history.*

Permission is hereby granted, free of charge, to any person obtaining a
copy of this software and associated documentation files (the "Software"),
to deal in the Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, sublicense,
and/or sell copies of the Software, and to permit persons to whom the
Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.

## Original utf8proc license ##

*Copyright (c) 2009, 2013 Public Software Group e. V., Berlin, Germany*

Permission is hereby granted, free of charge, to any person obtaining a
copy of this software and associated documentation files (the "Software"),
to deal in the Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, sublicense,
and/or sell copies of the Software, and to permit persons to whom the
Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.

## Unicode data license ##

This software contains data (`utf8proc_data.c`) derived from processing
the Unicode data files. The following license applies to that data:

**COPYRIGHT AND PERMISSION NOTICE**

*Copyright (c) 1991-2007 Unicode, Inc. All rights reserved. Distributed
under the Terms of Use in http://www.unicode.org/copyright.html.*

Permission is hereby granted, free of charge, to any person obtaining a
copy of the Unicode data files and any associated documentation (the "Data
Files") or Unicode software and any associated documentation (the
"Software") to deal in the Data Files or Software without restriction,
including without limitation the rights to use, copy, modify, merge,
publish, distribute, and/or sell copies of the Data Files or Software, and
to permit persons to whom the Data Files or Software are furnished to do
so, provided that (a) the above copyright notice(s) and this permission
notice appear with all copies of the Data Files or Software, (b) both the
above copyright notice(s) and this permission notice appear in associated
documentation, and (c) there is clear notice in each modified Data File or
in the Software as well as in the documentation associated with the Data
File(s) or Software that the data or software has been modified.

THE DATA FILES AND SOFTWARE ARE PROVIDED "AS IS", WITHOUT WARRANTY OF ANY
KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF
THIRD PARTY RIGHTS. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR HOLDERS
INCLUDED IN THIS NOTICE BE LIABLE FOR ANY CLAIM, OR ANY SPECIAL INDIRECT OR
CONSEQUENTIAL DAMAGES, OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF
USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER
TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR
PERFORMANCE OF THE DATA FILES OR SOFTWARE.

Except as contained in this notice, the name of a copyright holder shall
not be used in advertising or otherwise to promote the sale, use or other
dealings in these Data Files or Software without prior written
authorization of the copyright holder.

Unicode and the Unicode logo are trademarks of Unicode, Inc., and may be
registered in some jurisdictions. All other trademarks and registered
trademarks mentioned herein are the property of their respective owners.
```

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

## tinyasr (Apache-2.0)

- Component: tinyasr, commit `c2e03f26442ab2e4b9e14c3919a85eede2f86d84`, compiled unmodified into the 64-bit `libkirok_audio.so`; source copy in `android/rust/tinyasr`
- Project: https://github.com/dkaraush/tinyasr
- License: Apache License 2.0 — full text in `android/rust/tinyasr/LICENSE`; the app carries it too (Settings > 오픈소스 라이선스 > Apache License 2.0 전문)

## Apache Commons Compress (Apache-2.0)

- Component: `org.apache.commons:commons-compress` (safe tar.bz2 extraction of downloaded model archives)
- Project: https://commons.apache.org/proper/commons-compress/
- License: Apache License 2.0 — https://www.apache.org/licenses/LICENSE-2.0

## On-device transcription models (downloaded on demand, not bundled)

Downloaded from the upstream [k2-fsa/sherpa-onnx releases](https://github.com/k2-fsa/sherpa-onnx/releases), TinyASR from [its Hugging Face repository](https://huggingface.co/TelegramMessenger/TinyASR) at a fixed commit, with pinned SHA-256 and size checks. The app catalog (`android/app/src/main/assets/stt-catalog.json`) records the exact URL, checksum, license and attribution for each.

- **SenseVoice Small (2024-07-17 build)**, exported by sherpa-onnx from FunAudioLLM/SenseVoiceSmall (Alibaba Group): model weights under the FunASR Model Open Source License Agreement v1.1 — https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE (the SenseVoice and FunASR source code repositories are MIT; that license does not cover the weights). Attribution: FunAudioLLM/SenseVoiceSmall / FunASR (Alibaba Group). Offered in the GitHub release build only; the Google Play build does not list this model (its default on-device model is Nemotron 3.5).
- **Whisper Tiny** (OpenAI; ONNX export by sherpa-onnx): Apache-2.0 per the Hugging Face model card (https://huggingface.co/openai/whisper-tiny); the upstream OpenAI Whisper repository (https://github.com/openai/whisper) is MIT.
- **Whisper Large v3 Turbo** (OpenAI; ONNX export by sherpa-onnx): MIT per the Hugging Face model card (https://huggingface.co/openai/whisper-large-v3-turbo) and the upstream OpenAI Whisper repository (https://github.com/openai/whisper, MIT).
- **Nemotron 3.5 ASR Streaming 0.6B** (NVIDIA; ONNX export by sherpa-onnx): OpenMDW-1.1 (https://openmdw.ai/license/1-1/). Attribution: NVIDIA Nemotron 3.5 ASR Streaming 0.6B.
- **Parakeet TDT 0.6B v2 / v3** (NVIDIA; ONNX export by sherpa-onnx): CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/). Attribution: NVIDIA parakeet-tdt-0.6b-v2 / v3. NVIDIA does not endorse this app. v3 is hidden pending sherpa-onnx issue #4509.
- **Parakeet Unified EN 0.6B** (NVIDIA; ONNX export by sherpa-onnx): NVIDIA Open Model License (https://www.nvidia.com/en-us/agreements/enterprise-software/nvidia-open-model-license/). The downloaded archive includes the required notice files (`privacy.md`, `safety.md`, `bias.md`, `explainability.md`). NVIDIA does not endorse this app.
- **TinyASR Korean** (TelegramMessenger/TinyASR, dkaraush/tinyasr): Apache-2.0 (https://huggingface.co/TelegramMessenger/TinyASR/blob/main/LICENSE). According to its authors it was trained mostly on YODAS v3 (https://huggingface.co/datasets/espnet/yodas3, CC BY 3.0).
- **Silero VAD** (snakers4/silero-vad): MIT (https://github.com/snakers4/silero-vad/blob/master/LICENSE).
- **pyannote segmentation 3.0** (CNRS / pyannote): MIT (https://huggingface.co/pyannote/segmentation-3.0).
- **3D-Speaker CAM++** (Alibaba DAMO Academy / ModelScope): Apache-2.0 (https://www.modelscope.cn/models/iic/speech_campplus_sv_zh-cn_16k-common). Used both for speaker diarization and the local voice fingerprint feature.

## ONNX Runtime

- Component: ONNX Runtime 1.28.2, statically linked inside the sherpa-onnx AAR above; the unmodified static library that sherpa-onnx itself uses (https://github.com/csukuangfj/onnxruntime-libs, URL and hash in `android/sherpa/downloads.txt`)
- Project: https://github.com/microsoft/onnxruntime
- License: MIT
- It contains further libraries, among them ONNX (Apache-2.0), Abseil (Apache-2.0), Protocol Buffers (BSD-3-Clause), RE2 (BSD-3-Clause), FlatBuffers (Apache-2.0), Eigen (MPL-2.0), JSON for Modern C++ (MIT), Microsoft GSL (MIT) and cpuinfo (BSD-2-Clause). Their notices: https://github.com/microsoft/onnxruntime/blob/v1.28.2/ThirdPartyNotices.txt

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
