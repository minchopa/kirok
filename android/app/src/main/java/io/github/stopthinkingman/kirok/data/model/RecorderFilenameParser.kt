package io.github.stopthinkingman.kirok.data.model

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

data class ParsedRecordingName(
    val source: RecordingSource,
    /** Call counterpart (contact name or phone number) for call recordings. */
    val counterpart: String? = null,
    val recordedAt: LocalDateTime? = null,
    /** Sequence number for voice recorder files ("음성 012" → 12). */
    val index: Int? = null,
)

/**
 * Parses Samsung Galaxy recorder file names:
 *  - `통화 녹음 홍길동_241213_153012.m4a`
 *  - `Call recording 홍길동_241213_153012.m4a`
 *  - `음성 001.m4a`, `Voice 001.m4a`
 * The relative path (e.g. `Recordings/Call/`) is a stronger signal for calls.
 */
object RecorderFilenameParser {
    private val CALL = Regex(
        "^(?:통화\\s*녹음|Call\\s+recording)\\s+(.+?)_(\\d{6})_(\\d{6})(?:\\(\\d+\\))?\\.[A-Za-z0-9]+$",
        RegexOption.IGNORE_CASE,
    )
    private val VOICE = Regex("^(?:음성|Voice)\\s*(\\d+)(?:\\(\\d+\\))?\\.[A-Za-z0-9]+$", RegexOption.IGNORE_CASE)
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyMMddHHmmss")

    fun parse(displayName: String, relativePath: String? = null): ParsedRecordingName {
        val name = displayName.trim()
        CALL.matchEntire(name)?.let { m ->
            val (who, date, time) = m.destructured
            return ParsedRecordingName(
                source = RecordingSource.CALL,
                counterpart = who.trim().takeIf { it.isNotEmpty() },
                recordedAt = parseStamp(date + time),
            )
        }
        VOICE.matchEntire(name)?.let { m ->
            return ParsedRecordingName(source = RecordingSource.VOICE, index = m.groupValues[1].toIntOrNull())
        }
        val isCallPath = relativePath?.let { isCallFolder(it) } == true
        return ParsedRecordingName(source = if (isCallPath) RecordingSource.CALL else RecordingSource.VOICE)
    }

    fun isCallFolder(relativePath: String): Boolean {
        val segments = relativePath.trim('/').split('/').map { it.trim().lowercase() }
        return segments.any { it == "call" || it == "통화" || it == "통화 녹음" || it == "call recordings" }
    }

    private fun parseStamp(stamp: String): LocalDateTime? = try {
        LocalDateTime.parse(stamp, STAMP)
    } catch (_: DateTimeParseException) {
        null
    }
}
