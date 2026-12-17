package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** Progress of one on-device transcription job, persisted after every VAD segment (`filesDir/stt-jobs/<jobId>.json`). */
@Serializable
data class SttCheckpoint(
    val version: Int = 1,
    val jobId: String,
    val modelId: String,
    /** End time of the last fully processed VAD segment; segments ending at or before it are skipped on resume. */
    val processedUntilMs: Long = 0,
    val text: String = "",
    val words: List<TranscriptWord> = emptyList(),
    val diarized: Boolean = false,
    val diarizeEnabled: Boolean = false,
    val diarizeSpeakers: Int = 0,
) {
    fun append(segmentEndMs: Long, segmentText: String, segmentWords: List<TranscriptWord>): SttCheckpoint {
        val joinedText = when {
            segmentText.isBlank() -> text
            text.isBlank() -> segmentText
            else -> "$text $segmentText"
        }
        return copy(
            processedUntilMs = maxOf(processedUntilMs, segmentEndMs),
            text = joinedText,
            words = words + segmentWords,
        )
    }
}

class SttCheckpointStore(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jobIdRegex = Regex("^[a-f0-9-]{8,64}$", RegexOption.IGNORE_CASE)

    private fun file(jobId: String): File = File(dir, "$jobId.json")

    fun load(jobId: String): SttCheckpoint? {
        if (!jobIdRegex.matches(jobId)) return null
        val f = file(jobId)
        if (!f.isFile) return null
        return runCatching { json.decodeFromString(SttCheckpoint.serializer(), f.readText()) }.getOrNull()
            ?.takeIf { it.jobId == jobId && it.version == 1 }
    }

    fun save(checkpoint: SttCheckpoint) {
        require(jobIdRegex.matches(checkpoint.jobId)) { "invalid job id" }
        if (!dir.exists() && !dir.mkdirs()) error("cannot create stt-jobs folder")
        val target = file(checkpoint.jobId)
        val tmp = File(dir, "${checkpoint.jobId}.json.tmp")
        tmp.writeText(json.encodeToString(SttCheckpoint.serializer(), checkpoint))
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    fun delete(jobId: String) {
        if (!jobIdRegex.matches(jobId)) return
        file(jobId).delete()
        File(dir, "$jobId.json.tmp").delete()
    }
}
