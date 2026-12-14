package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity

/**
 * The single cut-off decision (V3_PLAUD_PLAN.md §4.3). Pure: no Android types. Called by the detector before
 * hashing (①), after hashing/duration with the latest source settings (②) and by the upload gate right before
 * budget reservation and submission (③). Nothing else compares file dates against cut-offs.
 *
 * Times are compared at second granularity (MediaStore stores seconds): a file in the same second as the
 * cut-off passes (`>=`).
 */
object IngestGate {
    data class FileTimes(
        /** MediaStore DATE_ADDED (SAF: null). */
        val dateAddedMs: Long?,
        /** DATE_MODIFIED / SAF COLUMN_LAST_MODIFIED (0 / missing → null). */
        val modifiedMs: Long?,
        /** Recording time parsed from the file name. */
        val nameTimeMs: Long?,
        /** Container creation time (METADATA_KEY_DATE); values before 2000 → null. */
        val mediaTimeMs: Long? = null,
    )

    enum class BlockReason(val labelKo: String) {
        BEFORE_CUTOFF("기준일 이전"),
        TIME_UNKNOWN("시각 불명"),
        SOURCE_OFF("폴더 일시중지"),
        NO_SOURCE("등록되지 않은 폴더"),
    }

    sealed interface Verdict {
        data class Admit(val auto: Boolean, val contentTimeMs: Long) : Verdict
        data class Block(val reason: BlockReason) : Verdict
    }

    /** Earliest instant worth keeping a timestamp for (container dates before 2000 are junk). */
    const val MIN_VALID_MS = 946_684_800_000L

    /**
     * A cut-off before the install time is only honoured when it was confirmed with count and cost (I4);
     * otherwise the gate closes at the install time.
     */
    fun effectiveCutoff(source: WatchSourceEntity, installMs: Long): Long =
        if (source.cutoffMs < installMs && source.cutoffConfirmedAtMs == null) installMs else source.cutoffMs

    fun evaluate(times: FileTimes, source: WatchSourceEntity?, installMs: Long, globalAuto: Boolean): Verdict {
        if (source == null || source.isExclude || source.removedAtMs != null) return Verdict.Block(BlockReason.NO_SOURCE)
        if (!source.enabled) return Verdict.Block(BlockReason.SOURCE_OFF)
        val cutoffSec = Math.floorDiv(effectiveCutoff(source, installMs), 1000L)
        fun sec(ms: Long) = Math.floorDiv(ms, 1000L)
        val added = times.dateAddedMs?.takeIf { it > 0 }
        if (added != null && sec(added) < cutoffSec) return Verdict.Block(BlockReason.BEFORE_CUTOFF)
        val content = listOfNotNull(
            times.modifiedMs?.takeIf { it > 0 },
            times.nameTimeMs?.takeIf { it > 0 },
            times.mediaTimeMs?.takeIf { it >= MIN_VALID_MS },
        ).minOrNull() ?: added ?: return Verdict.Block(BlockReason.TIME_UNKNOWN)
        // The earliest known time decides: a copied old recording keeps an old name / container date.
        if (sec(content) < cutoffSec) return Verdict.Block(BlockReason.BEFORE_CUTOFF)
        return Verdict.Admit(auto = source.autoProcess && globalAuto, contentTimeMs = content)
    }
}

/** METADATA_KEY_DATE parsing ("20241213T153012.000Z", "2024 12 13", …). Values before 2000 are junk → null. */
object MediaDates {
    private val FORMATS = listOf("yyyyMMdd'T'HHmmss.SSSX", "yyyyMMdd'T'HHmmssX", "yyyyMMdd'T'HHmmss.SSS'Z'", "yyyyMMdd'T'HHmmss")

    fun parse(raw: String?): Long? {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return null
        for (f in FORMATS) {
            val ms = runCatching {
                val fmt = java.text.SimpleDateFormat(f, java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                    isLenient = false
                }
                fmt.parse(v)?.time
            }.getOrNull()
            if (ms != null) return ms.takeIf { it >= IngestGate.MIN_VALID_MS }
        }
        return null
    }
}
