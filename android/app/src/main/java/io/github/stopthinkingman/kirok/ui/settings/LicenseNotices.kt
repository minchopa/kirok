package io.github.stopthinkingman.kirok.ui.settings

import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog
import io.github.stopthinkingman.kirok.voice.VoiceModelSpec

/**
 * Settings > 정보 > 오픈소스 라이선스: the one place that lists every third-party notice (THIRD_PARTY_NOTICES.md),
 * built from the bundled libraries plus the live on-device model catalogs so no downloaded model is missed.
 */
object LicenseNotices {
    data class Entry(val name: String, val license: String, val url: String, val note: String = "")
    data class Section(val title: String, val entries: List<Entry>)

    const val FULL_NOTICES_URL = "https://github.com/minchopa/kirok/blob/main/THIRD_PARTY_NOTICES.md"

    val libraries = listOf(
        Entry("sherpa-onnx", "Apache-2.0", "https://github.com/k2-fsa/sherpa-onnx",
            "2.0.4에서 앱이 쓰지 않는 기능을 빼고 직접 빌드해 앱에 포함 (수정 내용: android/sherpa/kirok.patch)"),
        Entry("ONNX Runtime", "MIT", "https://github.com/microsoft/onnxruntime",
            "sherpa-onnx AAR에 정적 링크 · Copyright (c) Microsoft Corporation"),
        Entry("OpenFst · Kaldi 계열 · Eigen · KISS FFT · fastcluster 외", "Apache-2.0 / MPL-2.0 / BSD / MIT",
            "https://github.com/minchopa/kirok/blob/main/THIRD_PARTY_NOTICES.md", "sherpa-onnx와 ONNX Runtime에 정적 링크된 라이브러리. 전체 목록과 고지는 링크 참고"),
        Entry("Symphonia", "MPL-2.0", "https://github.com/pdeljanov/Symphonia",
            "Rust 오디오 디코더 (AAC·MP3·WAV·FLAC), 수정 없이 libkirok_audio.so에 포함"),
        Entry("tinyasr", "Apache-2.0", "https://github.com/dkaraush/tinyasr", "한국어 전사 엔진, 수정 없이 libkirok_audio.so(64비트)에 포함"),
        Entry("jni · libc 외 Rust 크레이트", "MIT / Apache-2.0", "https://crates.io/crates/jni",
            "libkirok_audio.so의 JNI 바인딩과 기반 라이브러리"),
        Entry("Apache Commons Compress", "Apache-2.0", "https://commons.apache.org/proper/commons-compress/",
            "내려받은 모델 압축(tar.bz2) 해제"),
        Entry("Google Play services Auth", "Google APIs Terms of Service / Android SDK License",
            "https://developers.google.com/android/guides/setup", "Google Drive 백업 권한 요청 (독점 라이브러리)"),
        Entry("AndroidX · Jetpack Compose · Kotlin", "Apache-2.0", "https://developer.android.com/jetpack/androidx"),
        Entry("Material Symbols", "Apache-2.0", "https://github.com/google/material-design-icons", "앱 아이콘 글리프"),
    )

    /** Supporting downloads not in the catalog: VAD, segmentation (listed in THIRD_PARTY_NOTICES.md). */
    val supportFallback = listOf(
        Entry("Silero VAD", "MIT", "https://github.com/snakers4/silero-vad", "snakers4/silero-vad"),
        Entry("pyannote segmentation 3.0", "MIT", "https://huggingface.co/pyannote/segmentation-3.0", "CNRS / pyannote"),
        Entry("3D-Speaker CAM++ (화자 분리)", "Apache-2.0", "https://www.modelscope.cn/models/iic/speech_campplus_sv_zh-cn_16k-common",
            "Alibaba DAMO Academy / ModelScope"),
    )

    /** NVIDIA models carry this disclaimer; 3D-Speaker models carry the Apache notice. */
    const val NVIDIA_DISCLAIMER = "NVIDIA does not endorse this app."
    const val THREE_D_SPEAKER_NOTICE = "Copyright 2021-2024 Alibaba DAMO Academy / ModelScope 3D-Speaker contributors. " +
        "Licensed under the Apache License, Version 2.0."

    const val MIT_TEXT = """MIT License

Copyright (c) Microsoft Corporation. All rights reserved.

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE."""

    const val APACHE_TEXT = """Licensed under the Apache License, Version 2.0 (the "License"); you may not use these files except in compliance with the License. You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions and limitations under the License."""

    /** The whole Apache License 2.0, shipped with the app: whoever hands the app on hands the licence on with it. */
    const val APACHE_FULL_ASSET = "licenses/apache-2.0.txt"

    /** The licence file is wrapped for 75 columns; a phone wraps by itself, so only the paragraphs are kept. */
    fun paragraphs(text: String): String =
        text.trim().split(Regex("\\n\\s*\\n")).joinToString("\n\n") { p -> p.lines().joinToString(" ") { it.trim() }.trim() }

    private fun noteFor(name: String, attribution: String): String {
        val parts = listOfNotNull(attribution.takeIf { it.isNotBlank() },
            NVIDIA_DISCLAIMER.takeIf { name.contains("Parakeet", true) || name.contains("Nemotron", true) })
        return parts.joinToString(" · ")
    }

    /** Every notice section. All catalog models are listed (also ones hidden in this build) since notices must be complete. */
    fun sections(catalog: SttCatalog, voiceModels: List<VoiceModelSpec>): List<Section> {
        val stt = catalog.models.map { Entry(it.label, it.license, it.licenseUrl, noteFor(it.label, it.attribution)) }
        val support = catalog.support.map { Entry(it.label.ifBlank { it.id }, it.license, it.licenseUrl, it.attribution) }
        val fallback = if (support.isEmpty()) supportFallback else emptyList()
        val voice = voiceModels.map { v ->
            Entry(v.displayName, v.license, v.licenseUrl,
                if (v.displayName.startsWith("3D-Speaker")) THREE_D_SPEAKER_NOTICE else "WeSpeaker project (wenet-e2e/wespeaker) · ONNX 배포: sherpa-onnx")
        }
        return listOf(
            Section("앱에 포함된 라이브러리", libraries),
            Section("온디바이스 전사 모델 (필요할 때 내려받음)", stt),
            Section("음성 구간·화자 분리 모델", support + fallback),
            Section("음성 지문 모델", voice),
        )
    }
}
