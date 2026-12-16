# Third-Party Notices — Kirok (키록)

Kirok includes or supports the following third-party components for its optional local voice fingerprint feature. No model files are bundled in the APK; they are downloaded on demand with pinned SHA-256 checksums.

## ONNX Runtime

- Component: `com.microsoft.onnxruntime:onnxruntime-android` (and JVM test dependency `com.microsoft.onnxruntime:onnxruntime`)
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
