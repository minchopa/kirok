package io.github.stopthinkingman.kirok.data.index

import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.folders.FolderRules
import io.github.stopthinkingman.kirok.data.imports.ImportRules
import io.github.stopthinkingman.kirok.data.model.RecorderFilenameParser
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.ZoneId

/**
 * v3.1 §2: device audio index. A live MediaStore listing held in memory only (no table, nothing stored, no hashing,
 * no network — N1/N8). Pure: no Android types.
 *
 * §9.1 note: the date comparisons in [IndexFilter] are a display filter only, not an ingest decision. Files picked here
 * are explicit imports (I6) and never pass a cut-off; automatic ingest still goes through `IngestGate` alone.
 */

/** One MediaStore row as read by `DeviceAudioIndexer` (DATE_* in seconds, DURATION in ms). */
data class RawAudio(
    val uri: String,
    val displayName: String,
    val relativePath: String?,
    val volume: String?,
    val mimeType: String?,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateAddedSec: Long,
    val dateModifiedSec: Long,
    val isRecording: Boolean = false,
    val isRingtone: Boolean = false,
    val isNotification: Boolean = false,
    val isAlarm: Boolean = false,
)

enum class AudioKind { CALL, VOICE, OTHER }

enum class Existing { LIVE, DELETED }

data class IndexedAudio(
    val uri: String,
    val displayName: String,
    val relativePath: String?,
    val volume: String?,
    val mimeType: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateAddedMs: Long,
    val modifiedMs: Long?,
    /** Recording time written in the file name (Galaxy call recorder). */
    val nameTimeMs: Long?,
    val kind: AudioKind,
    val existing: Existing? = null,
    val existingId: Long? = null,
) {
    /** Period filter and sort key: the file-name time first. */
    val displayTimeMs: Long get() = nameTimeMs ?: modifiedMs ?: dateAddedMs
    val durationKnown: Boolean get() = durationMs > 0
}

/** What the DB already has (one bulk read, matched in memory: no per-row queries). */
data class KnownRecording(
    val id: Long,
    val mediaUri: String,
    val volume: String?,
    val relativePath: String?,
    val displayName: String,
    val sizeBytes: Long,
    val deleted: Boolean,
)

class KnownIndex(rows: List<KnownRecording>) {
    private val byUri = rows.associateBy { it.mediaUri }
    private val byLocation = rows.filter { it.relativePath != null }.associateBy { locKey(it.volume, it.relativePath!!, it.displayName, it.sizeBytes) }

    /** Canonical URI first, then location (volume, folder, name, size — v2 rows without a volume are primary). */
    fun match(uri: String, volume: String?, relativePath: String?, displayName: String, sizeBytes: Long): KnownRecording? =
        byUri[uri] ?: relativePath?.let { byLocation[locKey(volume, it, displayName, sizeBytes)] }

    private fun locKey(volume: String?, rel: String, name: String, size: Long) =
        listOf(volume ?: PRIMARY, FolderRules.normalize(rel), name, size.toString()).joinToString("\u0000")

    companion object { const val PRIMARY = "external_primary" }
}

/** §2.4: first matching rule wins; anything unclear is [AudioKind.OTHER] (closed side). */
object AudioClassifier {
    private val MIDI_MIME = setOf("audio/midi", "audio/x-midi", "audio/sp-midi", "audio/mid")
    private val TONE_EXT = setOf("mid", "midi", "imy", "ota", "rtttl", "rtx", "xmf", "mxmf")

    /** Rule 1: not audio, or a MIDI / ringtone format → not listed at all. */
    fun listed(mime: String?, displayName: String): Boolean {
        if (!ImportRules.mimeAllowed(mime)) return false
        val m = mime!!.lowercase().substringBefore(';').trim()
        if (m in MIDI_MIME) return false
        return displayName.substringAfterLast('.', "").lowercase() !in TONE_EXT
    }

    /** null = not listed (rule 1). [watched] = inside a registered watch folder. */
    fun classify(raw: RawAudio, watched: Boolean): AudioKind? {
        if (!listed(raw.mimeType, raw.displayName)) return null
        if (raw.isRingtone || raw.isNotification || raw.isAlarm) return AudioKind.OTHER
        val root = raw.relativePath?.let { FolderRules.normalize(it).lowercase().trim('/').substringBefore('/') }.orEmpty()
        if (root in FolderRules.NON_RECORDING_ROOTS && !raw.isRecording && !watched) return AudioKind.OTHER
        val recording = raw.isRecording || root == "recordings" || watched || FolderRules.looksLikeRecorderName(raw.displayName)
        if (!recording) return AudioKind.OTHER
        return if (RecorderFilenameParser.parse(raw.displayName, raw.relativePath).source == RecordingSource.CALL) AudioKind.CALL else AudioKind.VOICE
    }
}

object AudioIndex {
    /** Query cap (Bundle QUERY_ARG_LIMIT): "최근 20,000개만 표시". */
    const val QUERY_LIMIT = 20_000
    /** One import at a time (§2.6). */
    const val MAX_SELECT = 200
    const val MAX_SELECT_MESSAGE = "한 번에 ${MAX_SELECT}개까지 담을 수 있어요"

    fun build(
        rows: List<RawAudio>, known: KnownIndex, watch: List<String>, excluded: List<String>, zone: ZoneId = ZoneId.systemDefault(),
    ): List<IndexedAudio> = rows.mapNotNull { r ->
        val watched = r.relativePath != null && FolderRules.isWatched(r.relativePath, watch, excluded)
        val kind = AudioClassifier.classify(r, watched) ?: return@mapNotNull null
        val k = known.match(r.uri, r.volume, r.relativePath, r.displayName, r.sizeBytes)
        IndexedAudio(
            uri = r.uri, displayName = r.displayName, relativePath = r.relativePath, volume = r.volume,
            mimeType = r.mimeType!!, sizeBytes = r.sizeBytes, durationMs = maxOf(r.durationMs, 0L),
            dateAddedMs = r.dateAddedSec * 1000, modifiedMs = r.dateModifiedSec.takeIf { it > 0 }?.let { it * 1000 },
            nameTimeMs = RecorderFilenameParser.parse(r.displayName, r.relativePath).recordedAt?.atZone(zone)?.toInstant()?.toEpochMilli(),
            kind = kind,
            existing = k?.let { if (it.deleted) Existing.DELETED else Existing.LIVE },
            existingId = k?.id,
        )
    }.sortedByDescending { it.displayTimeMs }

    /** Card count (§2.2): recordings of every period not in the list yet. */
    fun offerCount(items: List<IndexedAudio>): Pair<Int, Int> {
        val fresh = items.filter { it.kind != AudioKind.OTHER && it.existing == null }
        return fresh.count { it.kind == AudioKind.CALL } to fresh.count { it.kind == AudioKind.VOICE }
    }

    /** "이미 있는 녹음" cannot be ticked (tap opens it); everything else can, one by one. */
    fun checkable(a: IndexedAudio) = a.existing != Existing.LIVE

    /** 전체 선택: visible CALL/VOICE not in the list (never OTHER, never a deleted one, never an unknown length). */
    fun selectAllTarget(a: IndexedAudio) = a.kind != AudioKind.OTHER && a.existing == null && a.durationKnown

    fun selectAll(visible: List<IndexedAudio>): Set<String> = visible.filter(::selectAllTarget).map { it.uri }.toSet()

    data class Totals(val count: Int, val totalMs: Long, val costMicros: Long)

    fun totals(items: List<IndexedAudio>, guard: BudgetGuard = BudgetGuard()) =
        Totals(items.size, items.sumOf { it.durationMs }, items.sumOf { guard.estimateMicros(it.durationMs) })

    fun canTake(selected: Int) = selected in 1..MAX_SELECT
}

enum class IndexPeriod(val labelKo: String, val days: Int?) {
    ALL("전체", null), D7("최근 7일", 7), D30("최근 30일", 30), D90("최근 90일", 90), SINCE("기준 날짜 이후", null)
}

enum class IndexKind(val labelKo: String) { ALL("전체"), CALL("통화"), VOICE("음성") }

/** §2.5 condition filter. Defaults = §6 #7: last 30 days · ≥ 10 s · recordings only · hide existing. */
data class IndexFilter(
    /** Empty = every folder. */
    val folders: Set<String> = emptySet(),
    val period: IndexPeriod = IndexPeriod.D30,
    /** [IndexPeriod.SINCE]: local date (00:00 in the device zone). */
    val sinceDate: LocalDate? = null,
    val minSec: Int = MIN_SEC,
    /** null = no upper limit. */
    val maxMin: Int? = null,
    val keyword: String = "",
    val kind: IndexKind = IndexKind.ALL,
    val includeOther: Boolean = false,
    val hideExisting: Boolean = true,
) {
    companion object {
        /** Not the minimum length of new recordings: among old ones very short files are mostly noise. */
        const val MIN_SEC = 10
    }

    fun periodStartMs(nowMs: Long, zone: ZoneId): Long? = when (period) {
        IndexPeriod.ALL -> null
        IndexPeriod.SINCE -> sinceDate?.atStartOfDay(zone)?.toInstant()?.toEpochMilli()
        else -> nowMs - period.days!! * 86_400_000L
    }

    fun matches(a: IndexedAudio, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        if (folders.isNotEmpty() && a.relativePath !in folders) return false
        periodStartMs(nowMs, zone)?.let { if (a.displayTimeMs < it) return false } // boundary (same second) included
        if (!a.durationKnown) { if (minSec > 0) return false } // "길이 확인 필요": hidden by the default filter
        else {
            if (a.durationMs < minSec * 1000L) return false
            maxMin?.let { if (a.durationMs > it * 60_000L) return false }
        }
        val words = keyword.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isNotEmpty()) { val n = a.displayName.lowercase(); if (!words.all { it in n }) return false }
        if (hideExisting && a.existing == Existing.LIVE) return false
        return when (kind) {
            IndexKind.ALL -> true
            IndexKind.CALL -> a.kind == AudioKind.CALL || a.kind == AudioKind.OTHER
            IndexKind.VOICE -> a.kind == AudioKind.VOICE || a.kind == AudioKind.OTHER
        } && (a.kind != AudioKind.OTHER || includeOther)
    }

    /** Recordings (main list) and the folded "기타 오디오 N개" section (only when [includeOther]). */
    fun apply(items: List<IndexedAudio>, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Pair<List<IndexedAudio>, List<IndexedAudio>> {
        val shown = items.filter { matches(it, nowMs, zone) }
        return shown.filter { it.kind != AudioKind.OTHER } to shown.filter { it.kind == AudioKind.OTHER }
    }

    /** Folders offered in the filter, with their file counts. */
    fun folderCounts(items: List<IndexedAudio>): List<Pair<String, Int>> =
        items.groupingBy { it.relativePath.orEmpty() }.eachCount().toList().sortedByDescending { it.second }

    /** N8: only period, length and kind are ever persisted (no keyword, no folders: names and paths stay in memory). */
    fun saved() = SavedIndexFilter(period.name, sinceDate?.toString(), minSec, maxMin, kind.name)
}

@Serializable
data class SavedIndexFilter(
    val period: String = IndexPeriod.D30.name,
    val sinceDate: String? = null,
    val minSec: Int = IndexFilter.MIN_SEC,
    val maxMin: Int? = null,
    val kind: String = IndexKind.ALL.name,
) {
    fun toFilter() = IndexFilter(
        period = IndexPeriod.entries.firstOrNull { it.name == period } ?: IndexPeriod.D30,
        sinceDate = sinceDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
        minSec = minSec.coerceIn(0, 3600),
        maxMin = maxMin?.takeIf { it > 0 },
        kind = IndexKind.entries.firstOrNull { it.name == kind } ?: IndexKind.ALL,
    )

    fun encode(): String = JSON.encodeToString(serializer(), this)

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** Missing / broken JSON → the §6 #7 defaults. */
        fun decode(json: String?): IndexFilter =
            json?.let { runCatching { JSON.decodeFromString(serializer(), it).toFilter() }.getOrNull() } ?: IndexFilter()
    }
}
