package io.github.stopthinkingman.kirok.data.library

import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupRows
import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.calendar.CalendarDraftRules
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.db.tagList
import io.github.stopthinkingman.kirok.data.model.MindNode
import io.github.stopthinkingman.kirok.data.model.MindmapBuilder
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.util.Hashing
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** Everything a document is made from. */
data class DocInput(
    val rec: RecordingEntity,
    val summaries: List<SummaryEntity> = emptyList(),
    val aliases: Map<String, String> = emptyMap(),
    val edits: List<TranscriptEditEntity> = emptyList(),
    val folder: String = "",
    val trashed: Boolean = false,
    val deviceId: String,
)

/** Marks of the values the web may change. Compared with the value of now, never by time. */
object DocMarks {
    fun title(title: String?): String = mark("title", title.orEmpty())
    fun note(note: String?): String = mark("note", note.orEmpty())
    fun tags(tags: List<String>): String = mark("tags", tags.joinToString("\n"))
    fun summary(key: String, text: String): String = mark("summary", key + "\n" + text)
    /** A check is its own mark: the bridge writes it from the value the web saw. */
    fun done(done: Boolean): String = if (done) "1" else "0"
    private fun mark(field: String, value: String) = Hashing.sha256Hex(field + "\n" + value).take(32)
}

object LibraryDocs {
    const val MAX_BYTES = 8 * 1024 * 1024
    const val CUT = "전사문이 길어 여기까지만 담았습니다."
    private val HEX = Regex("[0-9a-f]{32,}")
    private val json = Json { ignoreUnknownKeys = true }
    private val setSer = SetSerializer(String.serializer())

    fun uid(audioSha256: String?, deviceId: String, rowId: Long): String =
        audioSha256?.lowercase()?.takeIf { HEX.matches(it) }?.take(32) ?: Hashing.sha256Hex("id:$deviceId:$rowId").take(32)

    fun result(row: SummaryEntity): SummaryResult? =
        row.resultJson?.let { runCatching { json.decodeFromString(SummaryResult.serializer(), it) }.getOrNull() }

    /** The key a checked to-do is kept under (`summaries.todoStateJson`). */
    fun todoKey(section: String, item: String): String = Hashing.sha256Hex("$section/$item")

    /** Made of the text: after a new summary a check of the web lands on the same to-do or on none. */
    fun todoId(templateKey: String, key: String): String = Hashing.sha256Hex("$templateKey\n$key")

    /** The to-dos of a summary: [todoId] → [todoKey]. */
    fun todoKeys(row: SummaryEntity): Map<String, String> = result(row)?.sections().orEmpty().filter { it.isTodo }
        .flatMap { s -> s.items.map { todoKey(s.title, it) } }.associateBy { todoId(row.templateKey, it) }

    fun checks(row: SummaryEntity): Set<String> =
        row.todoStateJson?.let { runCatching { json.decodeFromString(setSer, it) }.getOrNull() }.orEmpty()

    fun checksJson(checks: Set<String>): String = json.encodeToString(setSer, checks)

    fun build(i: DocInput, zone: ZoneId = ZoneId.systemDefault(), maxBytes: Int = MAX_BYTES): LibraryDoc {
        val rec = i.rec
        val results = i.summaries.sortedWith(compareByDescending<SummaryEntity> { it.isPrimary }.thenBy { it.createdAtMs }.thenBy { it.id })
            .mapNotNull { row -> result(row)?.let { row to it } }
        val primary = results.firstOrNull { it.first.isPrimary }
        val type = rec.type ?: if (rec.source == RecordingSource.CALL) RecordingType.CALL else null
        val utterances = transcript(rec)?.let { EffectiveTranscript.build(it, i.edits) }.orEmpty()
        val names = EffectiveTranscript.names(utterances, i.aliases)
        fun name(speaker: String?) = speaker?.let { SpeakerLabels.display(it, names) }.orEmpty()
        val speakers = utterances.filter { it.speaker != null }.groupBy { name(it.speaker) }.map { (who, said) ->
            DocSpeaker(who, said.sumOf { (it.endMs - it.startMs).coerceAtLeast(0) }, said.sumOf { it.text.codePointCount(0, it.text.length) })
        }
        val doc = LibraryDoc(
            uid = uid(rec.audioSha256, i.deviceId, rec.id),
            title = rec.title ?: rec.displayName, titleAuto = !rec.titleEdited,
            recordedAt = recordedAt(rec, zone), durationMs = rec.durationMs,
            type = type?.wire.orEmpty(),
            typeLabel = if (type == RecordingType.CUSTOM) primary?.first?.templateName?.ifBlank { null } ?: type.labelKo else type?.labelKo.orEmpty(),
            folder = i.folder, counterpart = rec.counterpart.orEmpty(), starred = rec.starred, tags = rec.tagList,
            note = rec.userNote.orEmpty(), trashed = i.trashed,
            summaries = results.map { (row, r) -> summary(row, r) },
            speakers = speakers,
            transcript = utterances.filter { it.text.isNotBlank() }.map { DocLine(it.startMs, name(it.speaker), it.text) },
            base = DocBase(
                DocMarks.title(rec.title), DocMarks.note(rec.userNote), DocMarks.tags(rec.tagList),
                primary?.let { (row, r) -> DocMarks.summary(row.templateKey, r.summary) },
            ),
        )
        return fit(doc, maxBytes)
    }

    private fun recordedAt(rec: RecordingEntity, zone: ZoneId): String = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
        Instant.ofEpochMilli(rec.recordedAtMs ?: (rec.dateAddedSec * 1000)).truncatedTo(ChronoUnit.SECONDS).atZone(zone).toOffsetDateTime(),
    )

    private fun transcript(rec: RecordingEntity): Transcript? =
        rec.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
            ?: rec.transcriptText?.takeIf { it.isNotBlank() }?.let { Transcript(it) }

    private fun summary(row: SummaryEntity, r: SummaryResult): DocSummary {
        val checks = checks(row)
        val (todos, lists) = r.sections().partition { it.isTodo }
        fun one(heading: String, vararg items: String?) = items.filterNot { it.isNullOrBlank() }.filterNotNull().takeIf { it.isNotEmpty() }?.let { DocSection(heading, it) }
        return DocSummary(
            key = row.templateKey, name = row.templateName.ifBlank { r.type.labelKo }, primary = row.isPrimary,
            summary = r.summary, oneLiner = r.brief?.oneLiner.orEmpty(),
            sections = listOfNotNull(
                one("통화", r.call?.counterpart?.let { "상대: $it" }, r.call?.purpose?.let { "용건: $it" }),
                one("본문", r.memo?.body), one("인터뷰 대상", r.interview?.interviewee),
            ) + lists.map { DocSection(it.title, it.items) } + listOfNotNull(one("키워드", r.keywords.joinToString(", "))),
            todos = todos.flatMap { s ->
                s.items.map { item ->
                    val t = CalendarDraftRules.task(item)
                    // Whose list of a call it is in would be lost otherwise.
                    val owner = t.owner.ifEmpty { when (s.key) { "my_todos" -> "나"; "their_todos" -> "상대"; else -> "" } }
                    val key = todoKey(s.title, item)
                    DocTodo(t.text, owner, t.due, key in checks, todoId(row.templateKey, key))
                }
            },
            // The bridge puts the place and what to bring into one note.
            events = r.events.map { DocEvent(it.title, it.date, it.endDate, it.start, it.end, place = it.note, said = it.said) },
            mindmap = node(MindmapBuilder.forSummary(r)),
        )
    }

    private fun node(n: MindNode): DocNode = DocNode(n.label, n.children.map(::node))

    /** Leaves out the end of a transcript that makes the document too large, and says so in its last line. */
    private fun fit(doc: LibraryDoc, max: Int): LibraryDoc {
        if (size(doc.encode()) <= max) return doc
        fun line(l: DocLine) = size(LibraryJson.encodeToString(DocLine.serializer(), l)) + 1
        var left = max - size(doc.copy(transcript = listOf(DocLine(Long.MAX_VALUE, "", CUT))).encode())
        val kept = mutableListOf<DocLine>()
        for (l in doc.transcript) {
            val n = line(l)
            if (n > left) {
                // It may be the whole transcript in one line: as much of it as fits (a character takes at most 6 bytes).
                val room = (left - line(l.copy(text = ""))) / 6
                if (room > 0) kept += l.copy(text = l.text.codePoints(room))
                break
            }
            kept += l
            left -= n
        }
        return doc.copy(transcript = kept + DocLine(kept.lastOrNull()?.t ?: 0, "", CUT))
    }

    private fun size(s: String) = s.toByteArray(Charsets.UTF_8).size

    /** Reads what [build] needs. Null: no such recording. Throws when it cannot be read. */
    fun read(sql: BackupSql, id: Long, deviceId: String, trashed: Boolean = false): DocInput? {
        val rec = BackupRows.recording(BackupRows.toJson(BackupExporter.readRow(sql, id) ?: return null))
        return DocInput(
            rec, summaries(sql, id),
            sql.query("SELECT speaker, alias FROM speaker_aliases WHERE recordingId = ? ORDER BY rowid", listOf(id)).associate { it["speaker"] as String to it["alias"] as String },
            sql.query("SELECT wordStart, text, speaker FROM transcript_edits WHERE recordingId = ?", listOf(id))
                .map { TranscriptEditEntity(id, (it["wordStart"] as Number).toInt(), it["text"] as? String, it["speaker"] as? String, 0) },
            folder = rec.collectionId?.let { sql.query("SELECT name FROM collections WHERE id = ?", listOf(it)).firstOrNull()?.get("name") as? String }.orEmpty(),
            trashed = trashed, deviceId = deviceId,
        )
    }

    fun summaries(sql: BackupSql, id: Long): List<SummaryEntity> = sql.query(
        "SELECT id, templateKey, templateName, type, state, resultJson, todoStateJson, isPrimary, createdAtMs FROM summaries WHERE recordingId = ? AND resultJson IS NOT NULL", listOf(id),
    ).map {
        SummaryEntity(
            id = (it["id"] as Number).toLong(), recordingId = id, templateKey = it["templateKey"] as String, templateName = it["templateName"] as String,
            templateHash = "", type = it["type"] as String, state = it["state"] as String, resultJson = it["resultJson"] as String,
            todoStateJson = it["todoStateJson"] as? String, isPrimary = (it["isPrimary"] as Number).toInt() != 0, createdAtMs = (it["createdAtMs"] as Number).toLong(), updatedAtMs = 0,
        )
    }
}
