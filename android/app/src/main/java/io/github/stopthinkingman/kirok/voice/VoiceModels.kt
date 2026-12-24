package io.github.stopthinkingman.kirok.voice

/** Catalog entry for an on-demand downloaded speaker embedding model. */
data class VoiceModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    val license: String,
    val licenseUrl: String,
    /** Directory in the on-device model store. */
    val storeId: String = id,
)

/**
 * M0 candidate models. Embedding dimension is intentionally absent here: it is read from each
 * model by [VoiceEmbedder] (sherpa reads it from the ONNX metadata).
 */
object VoiceModels {
    const val DEFAULT_ID = "campplus_zh_cn_16k_common"

    val campplusZhCnCommon = VoiceModelSpec(
        id = DEFAULT_ID,
        displayName = "3D-Speaker CAM++ zh-cn 16k common",
        fileName = "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
        sha256 = "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25",
        sizeBytes = 28_281_139L,
        license = "Apache-2.0",
        licenseUrl = "https://www.modelscope.cn/models/iic/speech_campplus_sv_zh-cn_16k-common",
        storeId = "campplus-zh-cn-16k-common",
    )

    val wespeakerResnet34Lm = VoiceModelSpec(
        id = "wespeaker_en_voxceleb_resnet34_lm",
        displayName = "WeSpeaker VoxCeleb ResNet34-LM",
        fileName = "wespeaker_en_voxceleb_resnet34_LM.onnx",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/wespeaker_en_voxceleb_resnet34_LM.onnx",
        sha256 = "ce2c5db3fb2c438f1d58de35577c951bc27ea0d41ef74968de4a480a1a59e39b",
        sizeBytes = 26_530_589L,
        license = "CC-BY-4.0",
        licenseUrl = "https://huggingface.co/Wespeaker/wespeaker-voxceleb-resnet34-LM",
    )

    val eres2netBase200k = VoiceModelSpec(
        id = "eres2net_base_200k_zh_cn_16k_common",
        displayName = "3D-Speaker ERes2Net-Base 200k zh-cn 16k common",
        fileName = "3dspeaker_speech_eres2net_base_200k_sv_zh-cn_16k-common.onnx",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_eres2net_base_200k_sv_zh-cn_16k-common.onnx",
        sha256 = "78d4730ad5a6dc1ed86914e2d76c796c6bfc6852f558dd1cbb9b16abd3c3f672",
        sizeBytes = 39_593_766L,
        license = "Apache-2.0",
        licenseUrl = "https://www.modelscope.cn/models/iic/speech_eres2net_base_200k_sv_zh-cn_16k-common",
    )

    val candidates: List<VoiceModelSpec> = listOf(
        campplusZhCnCommon,
        wespeakerResnet34Lm,
        eres2netBase200k,
    )

    val default: VoiceModelSpec = campplusZhCnCommon

    fun byId(id: String): VoiceModelSpec? = candidates.firstOrNull { it.id == id }
}
