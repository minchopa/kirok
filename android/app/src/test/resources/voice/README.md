# Voice test vectors (synthetic)

These files are golden vectors for the JVM unit tests in
`android/app/src/test/java/io/github/stopthinkingman/kirok/voice/`. None of them is derived from a
human recording: the only audio input is a 1-second synthetic signal.

## Input signal

`VoiceTestSupport.syntheticSignal()` defines it: 16,000 samples at 16 kHz, made of
220 Hz + 660 Hz + 1,320 Hz sine tones under a 3 Hz amplitude envelope, plus pseudo-noise from a fixed
linear congruential generator (seed 12345, amplitude ±0.04). The same signal is stored in
`fbank_golden.bin`, so the tests can check that it has not changed.

## Files

| File | Contents |
|---|---|
| `fbank_golden.bin` | Little-endian: `int32 samples, int32 frames, int32 bins`, then the synthetic samples (`float32`), then the 80-bin log-mel filterbank of that signal (100 frames, Kaldi-compatible settings), raw and after mean normalization. Used by `FbankGoldenTest`. |
| `embedding_campplus_zh_cn_16k_common.f32` | Little-endian `int32 dim` (192) + `dim` × `float32`: the speaker embedding of the synthetic signal from 3D-Speaker CAM++ (`3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`, Apache-2.0). |
| `embedding_eres2net_base_200k_zh_cn_16k_common.f32` | Same format (512 floats): 3D-Speaker ERes2Net-Base 200k (`3dspeaker_speech_eres2net_base_200k_sv_zh-cn_16k-common.onnx`, Apache-2.0). |
| `embedding_wespeaker_en_voxceleb_resnet34_lm.f32` | Same format (256 floats): WeSpeaker ResNet34-LM (`wespeaker_en_voxceleb_resnet34_LM.onnx`, CC BY 4.0). |

## How they were generated

A Python reference implementation (NumPy filterbank / kaldi-native-fbank plus ONNX Runtime) computed
the filterbank and ran each speaker model (sherpa-onnx `speaker-recongition-models` release) on the
synthetic signal, then wrote the files in the formats above. The embedding vectors are model outputs
for that tone-and-noise input. They contain no voice data.

`VoiceEmbedderJvmTest` re-computes each embedding with the app's Kotlin pipeline and expects a cosine
similarity of at least 0.999. The test is skipped when the `.onnx` model is not found locally (it looks in
`KIROK_VOICE_MODEL_DIR`, `/tmp/kirok-models` or `build/voice-models`).
