package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Progress of one on-device transcription job. Words and text accumulate in place (no per-segment copies);
 * [SttCheckpointStore] persists each segment as one appended line.
 */
class SttCheckpoint(
    val jobId: String,
    val modelId: String,
    processedUntilMs: Long = 0,
    text: String = "",
    words: List<TranscriptWord> = emptyList(),
    var diarized: Boolean = false,
    val diarizeEnabled: Boolean = false,
    val diarizeSpeakers: Int = 0,
    /** The VAD + recognition pass reached the end of the recording; a resume goes straight to diarization. */
    var passComplete: Boolean = false,
    /** Why diarization was skipped (shown on the detail screen); null while it may still run. */
    var diarizeNote: String? = null,
) {
    /** End time of the last fully processed VAD segment; segments ending at or before it are skipped on resume. */
    var processedUntilMs: Long = processedUntilMs
        private set
    private val textBuf = StringBuilder(text)
    private var wordList = ArrayList(words)

    val text: String get() = textBuf.toString()
    val words: List<TranscriptWord> get() = wordList

    fun append(segmentEndMs: Long, segmentText: String, segmentWords: List<TranscriptWord>): SttCheckpoint {
        if (segmentText.isNotBlank()) {
            if (textBuf.isNotBlank()) textBuf.append(' ')
            textBuf.append(segmentText)
        }
        processedUntilMs = maxOf(processedUntilMs, segmentEndMs)
        wordList.addAll(segmentWords)
        return this
    }

    /** Diarization result: the same words with speakers. */
    fun replaceWords(words: List<TranscriptWord>) {
        wordList = ArrayList(words)
    }
}

/**
 * Checkpoints as JSON Lines (version 2, `filesDir/stt-jobs/<jobId>.jsonl`): a header line, then one appended line per
 * recognized segment or state change, so the bytes written grow with the transcript instead of its square.
 * Version 1 files (`<jobId>.json`, one JSON object rewritten per segment) still load and are converted.
 * A line torn by a kill is dropped (and truncated) on load: its segment is simply recognized again.
 */
class SttCheckpointStore(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    private val jobIdRegex = Regex("^[a-f0-9-]{8,64}$", RegexOption.IGNORE_CASE)

    /** Bytes written through this store (perf measurement). */
    @Volatile var bytesWritten: Long = 0
        private set

    @Serializable
    private data class Header(
        val version: Int,
        val jobId: String,
        val modelId: String,
        val diarizeEnabled: Boolean = false,
        val diarizeSpeakers: Int = 0,
    )

    /** One appended record: a recognized segment (endMs + text + words) and/or a state change. */
    @Serializable
    private data class Line(
        val endMs: Long? = null,
        val text: String? = null,
        val words: List<TranscriptWord>? = null,
        val passComplete: Boolean? = null,
        val diarizeNote: String? = null,
    )

    @Serializable
    private data class V1(
        val version: Int = 1,
        val jobId: String,
        val modelId: String,
        val processedUntilMs: Long = 0,
        val text: String = "",
        val words: List<TranscriptWord> = emptyList(),
        val diarized: Boolean = false,
        val diarizeEnabled: Boolean = false,
        val diarizeSpeakers: Int = 0,
    )

    private fun file(jobId: String): File = File(dir, "$jobId.jsonl")
    private fun v1File(jobId: String): File = File(dir, "$jobId.json")

    fun load(jobId: String): SttCheckpoint? {
        if (!jobIdRegex.matches(jobId)) return null
        val f = file(jobId)
        if (f.isFile) return runCatching { loadV2(jobId, f) }.getOrNull()
        val legacy = v1File(jobId)
        if (!legacy.isFile) return null
        val v1 = runCatching { json.decodeFromString(V1.serializer(), legacy.readText()) }.getOrNull()
            ?.takeIf { it.jobId == jobId && it.version == 1 } ?: return null
        val cp = SttCheckpoint(
            jobId = v1.jobId, modelId = v1.modelId, processedUntilMs = v1.processedUntilMs, text = v1.text,
            words = v1.words, diarized = v1.diarized, diarizeEnabled = v1.diarizeEnabled, diarizeSpeakers = v1.diarizeSpeakers,
        )
        // Continue in version 2: later segments are appended.
        save(cp)
        return cp
    }

    private fun loadV2(jobId: String, f: File): SttCheckpoint? {
        val bytes = f.readBytes()
        var pos = 0
        var validEnd = 0
        var cp: SttCheckpoint? = null
        while (pos < bytes.size) {
            val nl = bytes.indexOf('\n'.code.toByte(), pos)
            if (nl < 0) break // torn last line (no newline)
            val line = String(bytes, pos, nl - pos, Charsets.UTF_8)
            val ok = runCatching {
                if (cp == null) {
                    val h = json.decodeFromString(Header.serializer(), line)
                    if (h.version != 2 || h.jobId != jobId) return null
                    cp = SttCheckpoint(
                        jobId = h.jobId, modelId = h.modelId,
                        diarizeEnabled = h.diarizeEnabled, diarizeSpeakers = h.diarizeSpeakers,
                    )
                } else {
                    val l = json.decodeFromString(Line.serializer(), line)
                    val c = cp!!
                    if (l.endMs != null) c.append(l.endMs, l.text.orEmpty(), l.words.orEmpty())
                    if (l.passComplete != null) c.passComplete = l.passComplete
                    if (l.diarizeNote != null) c.diarizeNote = l.diarizeNote
                }
            }.isSuccess
            if (!ok) break
            pos = nl + 1
            validEnd = pos
        }
        if (validEnd < bytes.size) RandomAccessFile(f, "rw").use { it.setLength(validEnd.toLong()) }
        return cp
    }

    private fun ByteArray.indexOf(b: Byte, from: Int): Int {
        for (i in from until size) if (this[i] == b) return i
        return -1
    }

    /** Writes the whole checkpoint (header + one line with everything so far), replacing any older file. */
    fun save(checkpoint: SttCheckpoint) {
        require(jobIdRegex.matches(checkpoint.jobId)) { "invalid job id" }
        if (!dir.exists() && !dir.mkdirs()) error("cannot create stt-jobs folder")
        val header = json.encodeToString(
            Header.serializer(),
            Header(2, checkpoint.jobId, checkpoint.modelId, checkpoint.diarizeEnabled, checkpoint.diarizeSpeakers),
        )
        val sb = StringBuilder(header).append('\n')
        val hasContent = checkpoint.processedUntilMs > 0 || checkpoint.words.isNotEmpty() || checkpoint.text.isNotEmpty()
        val state = Line(
            endMs = if (hasContent) checkpoint.processedUntilMs else null,
            text = checkpoint.text.takeIf { hasContent },
            words = checkpoint.words.takeIf { hasContent },
            passComplete = checkpoint.passComplete.takeIf { it },
            diarizeNote = checkpoint.diarizeNote,
        )
        if (state != Line()) sb.append(json.encodeToString(Line.serializer(), state)).append('\n')
        val target = file(checkpoint.jobId)
        val tmp = File(dir, "${checkpoint.jobId}.jsonl.tmp")
        tmp.writeText(sb.toString())
        bytesWritten += tmp.length()
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
        v1File(checkpoint.jobId).delete()
    }

    /** Adds one recognized segment to [checkpoint] and appends it to the file. */
    fun appendSegment(checkpoint: SttCheckpoint, segmentEndMs: Long, segmentText: String, segmentWords: List<TranscriptWord>) {
        checkpoint.append(segmentEndMs, segmentText, segmentWords)
        appendLine(checkpoint, Line(endMs = segmentEndMs, text = segmentText, words = segmentWords))
    }

    /** Appends the current pass/diarization state of [checkpoint]. */
    fun saveState(checkpoint: SttCheckpoint) {
        appendLine(checkpoint, Line(passComplete = checkpoint.passComplete, diarizeNote = checkpoint.diarizeNote))
    }

    private fun appendLine(checkpoint: SttCheckpoint, line: Line) {
        require(jobIdRegex.matches(checkpoint.jobId)) { "invalid job id" }
        val f = file(checkpoint.jobId)
        if (!f.isFile) return save(checkpoint)
        val bytes = (json.encodeToString(Line.serializer(), line) + "\n").toByteArray(Charsets.UTF_8)
        FileOutputStream(f, true).use { it.write(bytes) }
        bytesWritten += bytes.size
    }

    /** Current checkpoint file size (perf measurement). */
    fun sizeOf(jobId: String): Long = if (jobIdRegex.matches(jobId)) file(jobId).length() else 0L

    /**
     * Start cleanup: deletes the files (v1, v2 and their temp files) of jobs no row refers to. [activeRefs] is every
     * `dev:<jobId>` still stored on a recording; those checkpoints are what an interrupted job continues from, however
     * old they are. The file is written just before its row, so files younger than [SWEEP_GRACE_MS] are left for the
     * next start. Files are listed before [activeRefs] is read.
     */
    suspend fun sweepOrphans(nowMs: Long, activeRefs: suspend () -> Collection<String>): Int {
        val files = dir.listFiles()?.filter { f -> SUFFIXES.any { f.name.endsWith(it) } }.orEmpty()
        if (files.isEmpty()) return 0
        val active = activeRefs().mapTo(HashSet()) { it.removePrefix("dev:") }
        return files.count { f ->
            f.name.substringBefore('.') !in active && nowMs - f.lastModified() >= SWEEP_GRACE_MS && f.delete()
        }
    }

    fun exists(jobId: String): Boolean = jobIdRegex.matches(jobId) && (file(jobId).isFile || v1File(jobId).isFile)

    fun delete(jobId: String) {
        if (!jobIdRegex.matches(jobId)) return
        file(jobId).delete()
        File(dir, "$jobId.jsonl.tmp").delete()
        v1File(jobId).delete()
        File(dir, "$jobId.json.tmp").delete()
    }

    companion object {
        const val SWEEP_GRACE_MS = 10 * 60_000L
        private val SUFFIXES = listOf(".jsonl", ".jsonl.tmp", ".json", ".json.tmp")
    }
}
