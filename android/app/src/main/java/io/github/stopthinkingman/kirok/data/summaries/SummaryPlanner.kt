package io.github.stopthinkingman.kirok.data.summaries

import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.network.bridge.CustomTemplateWire
import io.github.stopthinkingman.kirok.network.bridge.NoteWire
import io.github.stopthinkingman.kirok.network.bridge.SummaryRequest
import io.github.stopthinkingman.kirok.util.Hashing
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Pure decisions of the multi-summary flow (V3_PLAUD_PLAN.md §3.4, §6.1–6.3). */
object SummaryPlanner {
    const val MAX_NOTES = 50
    const val MAX_NOTE_TEXT = 500
    const val MAX_NOTES_TOTAL = 8000
    const val PROMPT_VERSION = "v3"
    private val listSer = ListSerializer(String.serializer())
    private val keyJson = Json { encodeDefaults = true; explicitNulls = false }

    data class Choice(val key: String, val wire: String, val name: String, val custom: SummaryTemplateEntity? = null) {
        val hash: String get() = custom?.let(::templateHash).orEmpty()
    }

    /**
     * Template order (§3.4): explicit choice → the folder's default → `call` for call recordings → the global default
     * → `auto`. A folder default that is gone (deleted user template) or not supported by this bridge falls through;
     * an explicit choice is never silently downgraded (the caller turns that into "조치 필요").
     */
    fun resolve(
        rec: RecordingEntity, source: WatchSourceEntity?, s: AppSettings, customOf: (Long) -> SummaryTemplateEntity?,
    ): Choice {
        val caps = s.bridgeCapabilities
        if (rec.summaryTemplate != RecordingType.AUTO && rec.summaryTemplate != RecordingType.CUSTOM) return builtin(rec.summaryTemplate)
        usable(source?.defaultTemplateKey, caps, customOf)?.let { return it }
        if (rec.source == RecordingSource.CALL) return builtin(
            if (caps.autoInterview && !s.lockCalls) RecordingType.AUTO else RecordingType.CALL,
        )
        if (rec.includeMindmap != null) return builtin(RecordingType.AUTO) // v2: explicit re-summary with AUTO
        if (caps.supportsTemplate(s.defaultTemplate.wire)) return builtin(s.defaultTemplate)
        return builtin(RecordingType.AUTO)
    }

    fun builtin(t: RecordingType) = Choice(TemplateKey.of(t).key, t.wire, t.labelKo)

    /** Choice for an explicit key (detail screen "요약 추가"); null when it cannot run on this bridge. */
    fun forKey(key: String, caps: BridgeCapabilities, customOf: (Long) -> SummaryTemplateEntity?): Choice? = usable(key, caps, customOf)

    private fun usable(key: String?, caps: BridgeCapabilities, customOf: (Long) -> SummaryTemplateEntity?): Choice? =
        when (val k = TemplateKey.parse(key)) {
            is TemplateKey.Builtin -> if (!k.type.requiresNewBridge || caps.supportsTemplate(k.type.wire)) builtin(k.type) else null
            is TemplateKey.Custom -> customOf(k.id)?.takeIf { it.deletedAtMs == null && caps.customTemplate }
                ?.let { Choice(k.key, RecordingType.CUSTOM.wire, it.name, it) }
            null -> null
        }

    fun sections(t: SummaryTemplateEntity): List<String> =
        runCatching { Json.decodeFromString(listSer, t.sectionsJson) }.getOrDefault(emptyList())

    fun templateHash(t: SummaryTemplateEntity): String =
        Hashing.sha256Hex(listOf(t.name, t.instructions, sections(t).joinToString("\u0001"), t.language, t.includeMindmap.toString()).joinToString("\u0000")).take(16)

    fun customWire(t: SummaryTemplateEntity) = CustomTemplateWire(t.name.take(40), t.instructions.take(2000), sections(t).take(8).map { it.take(30) })

    /**
     * Total notes before truncation vs how many actually fit in [notes]. [cutByCount] is the 50-item limit and
     * [cutByLength] is the 8,000-char total; both can apply to the same input.
     */
    data class NotesCoverage(
        val total: Int,
        val sent: Int,
        val cutByCount: Boolean = false,
        val cutByLength: Boolean = false,
    )

    private fun notesList(moments: List<MomentEntity>, userNote: String?): List<NoteWire> {
        val out = mutableListOf<NoteWire>()
        userNote?.trim()?.takeIf { it.isNotEmpty() }?.let { out += NoteWire("", "note", it.take(MAX_NOTE_TEXT)) }
        for (m in moments.sortedBy { it.tMs }) {
            val t = TranscriptFormatter.timestamp(m.tMs)
            m.text?.trim()?.takeIf { it.isNotEmpty() }?.let { out += NoteWire(t, "note", it.take(MAX_NOTE_TEXT)) }
            m.photoText?.trim()?.takeIf { it.isNotEmpty() }?.let { out += NoteWire(t, "photo", it.take(MAX_NOTE_TEXT)) }
            if (m.text.isNullOrBlank() && m.photoText.isNullOrBlank()) out += NoteWire(t, "mark", "표시")
        }
        return out
    }

    private fun trimNotes(out: List<NoteWire>): List<NoteWire> {
        var list = out.take(MAX_NOTES)
        while (list.sumOf { it.text.length } > MAX_NOTES_TOTAL) {
            val photo = list.indexOfLast { it.kind == "photo" }
            list = if (photo >= 0) list.filterIndexed { i, _ -> i != photo } else list.dropLast(1)
        }
        return list
    }

    /**
     * Moments + the whole-recording note → `notes[]` within the bridge limits (50 items, 500 chars each, 8000 total).
     * Over the total, photo text is cut first, then the latest notes.
     */
    fun notes(moments: List<MomentEntity>, userNote: String?): List<NoteWire> = trimNotes(notesList(moments, userNote))

    fun notesCoverage(moments: List<MomentEntity>, userNote: String?): NotesCoverage {
        val all = notesList(moments, userNote)
        val sent = trimNotes(all)
        val capped = all.take(MAX_NOTES)
        return NotesCoverage(
            total = all.size,
            sent = sent.size,
            cutByCount = all.size > MAX_NOTES,
            cutByLength = sent.size < capped.size,
        )
    }

    /** Notice line for the direct-writing header; null when nothing was cut. */
    fun notesCoverageNotice(c: NotesCoverage): String? = when {
        c.sent >= c.total -> null
        c.cutByCount && c.cutByLength -> "메모·표시 ${c.total}개 중 개수·길이 제한으로 앞의 ${c.sent}개만 요약에 반영돼요"
        c.cutByLength -> "메모·표시 ${c.total}개 중 길이 제한으로 앞의 ${c.sent}개만 요약에 반영돼요"
        else -> "메모·표시 ${c.total}개 중 앞의 ${c.sent}개만 요약에 반영돼요"
    }

    fun notesHash(notes: List<NoteWire>): String =
        if (notes.isEmpty()) "" else Hashing.sha256Hex(notes.joinToString("\n") { "${it.t}\u0001${it.kind}\u0001${it.text}" }).take(16)

    /**
     * v3 idempotency key (§6.1): `<audioSha>:v3:<first 16 of sha256(request without the key)>`. Any input change —
     * corrections, speaker names, notes, glossary, template content, language, options, provider — changes the key,
     * so a stale cached result can never come back after an edit.
     */
    fun requestKey(audioSha: String, request: SummaryRequest): String {
        val body = keyJson.encodeToString(SummaryRequest.serializer(), request.copy(idempotencyKey = ""))
        return "$audioSha:$PROMPT_VERSION:" + Hashing.sha256Hex(body).take(16)
    }

    /** "표시 N개가 요약에 반영되지 않았어요" — notes changed since the summary was made. */
    fun notesStale(summaryNotesHash: String?, currentNotesHash: String): Boolean = (summaryNotesHash ?: "") != currentNotesHash

    /** An `auto` row whose result resolved to a concrete type moves to that type's key (§6.1); null = keep. */
    fun autoResolvedKey(rowKey: String, type: RecordingType): String? =
        if (rowKey == TemplateKey.of(RecordingType.AUTO).key && type != RecordingType.AUTO && type != RecordingType.CUSTOM) TemplateKey.of(type).key else null

    /** A failed (re-)generation keeps the last good result; [pending] = retry later (offline/busy) instead of FAILED. */
    fun failed(row: io.github.stopthinkingman.kirok.data.db.SummaryEntity, reason: String, pending: Boolean, now: Long) = row.copy(
        state = if (pending) io.github.stopthinkingman.kirok.data.db.SummaryEntity.STATE_PENDING else io.github.stopthinkingman.kirok.data.db.SummaryEntity.STATE_FAILED,
        stateReason = reason, updatedAtMs = now,
    )

    /** After deleting the primary: the most recently updated summary that has a result, or none. */
    fun nextPrimary(rows: List<io.github.stopthinkingman.kirok.data.db.SummaryEntity>): io.github.stopthinkingman.kirok.data.db.SummaryEntity? =
        rows.filter { it.resultJson != null }.maxByOrNull { it.updatedAtMs }

    /** "교정 전 전사 기준" — the transcript was corrected after the summary was made. */
    fun transcriptStale(summaryInputRev: Int, transcriptRev: Int): Boolean = summaryInputRev < transcriptRev
}
