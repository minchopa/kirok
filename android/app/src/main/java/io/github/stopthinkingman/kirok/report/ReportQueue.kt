package io.github.stopthinkingman.kirok.report

import java.io.File
import java.time.Instant
import java.time.ZoneOffset

/**
 * Reports waiting in [dir], one file each: `q-<created>-<fingerprint>.json` holds exactly what would be sent. The same error
 * again only raises the count of its file. Not thread-safe; [Reports] holds the lock.
 */
class ReportQueue(private val dir: File) {
    class Entry(val file: File, val createdMs: Long, val fingerprint: String)

    /** Oldest first. */
    fun entries(): List<Entry> = dir.listFiles().orEmpty().mapNotNull { f ->
        NAME.matchEntire(f.name)?.let { Entry(f, it.groupValues[1].toLongOrNull() ?: 0L, it.groupValues[2]) }
    }.sortedBy { it.createdMs }

    /** False when it was refused: over the day's limit, or not fit to be stored. */
    fun add(report: Report, nowMs: Long): Boolean {
        val fp = ReportBuilder.fingerprint(report)
        expire(nowMs)
        val same = entries().find { it.fingerprint == fp }?.file
        val old = same?.let { ReportScrub.check(it.readText()) }
        val text = Report.encode(old?.copy(count = (old.count + 1).coerceAtMost(Report.MAX_COUNT)) ?: report)
        if (ReportScrub.check(text) == null) return false
        if (same != null && old != null) {
            writeWhole(same, text)
            return true
        }
        same?.delete()
        if (!countNew(nowMs)) return false
        writeWhole(File(dir, "q-$nowMs-$fp.json"), text)
        entries().dropLast(MAX_FILES).forEach { it.file.delete() }
        return true
    }

    fun expire(nowMs: Long) = entries().filter { nowMs - it.createdMs > KEEP_MS || it.createdMs > nowMs + DAY_MS }.forEach { it.file.delete() }

    /** The day and how many reports it brought. Counted apart from the files, which go once they are sent. */
    private fun countNew(nowMs: Long): Boolean {
        val day = Instant.ofEpochMilli(nowMs).atOffset(ZoneOffset.UTC).toLocalDate().toString()
        val f = File(dir, "day")
        val (d, n) = runCatching { f.readText().split(' ') }.getOrNull()?.takeIf { it.size == 2 } ?: listOf(day, "0")
        val count = if (d == day) n.toIntOrNull() ?: 0 else 0
        if (count >= MAX_NEW_PER_DAY) return false
        writeWhole(f, "$day ${count + 1}")
        return true
    }

    // ---- sending. A line per fingerprint: how often it was tried in vain, and when it may go out again.

    private class Tries(val inVain: Int, val notBeforeMs: Long) {
        /** A time further away than any that is ever set was written under another clock. */
        fun waitMs(nowMs: Long) = (notBeforeMs - nowMs).takeIf { it in 1..DAY_MS } ?: 0L
    }

    private val sending get() = File(dir, "sending")

    private fun readTries() = LinkedHashMap<String, Tries>().also { m ->
        runCatching { sending.readLines() }.getOrDefault(emptyList()).forEach { l ->
            l.split(' ').takeIf { it.size == 3 }?.let { m[it[0]] = Tries(it[1].toIntOrNull() ?: 0, it[2].toLongOrNull() ?: 0L) }
        }
    }

    private fun writeTries(all: Map<String, Tries>, nowMs: Long) {
        val waiting = entries().map { it.fingerprint }.toSet()
        val kept = all.filter { (fp, t) -> t.waitMs(nowMs) > 0 || t.inVain > 0 && fp in waiting }
        writeWhole(sending, kept.entries.joinToString("\n") { (fp, t) -> "$fp ${t.inVain} ${t.notBeforeMs}" })
    }

    /** The oldest report that may go out now. What fails the last look is deleted. */
    fun next(nowMs: Long): Report? {
        expire(nowMs)
        val tries = readTries()
        for (e in entries()) {
            if ((tries[e.fingerprint]?.waitMs(nowMs) ?: 0) > 0) continue
            ReportScrub.check(e.file.readText())?.let { return it }
            e.file.delete()
        }
        return null
    }

    /** Until the next report may go out; null when none waits. */
    fun waitMs(nowMs: Long): Long? {
        expire(nowMs)
        val tries = readTries()
        return entries().minOfOrNull { tries[it.fingerprint]?.waitMs(nowMs) ?: 0 }
    }

    /** [report] is settled: taken by the relay, or refused for good. The same error waits a day before it is sent again. */
    fun done(report: Report, nowMs: Long, newId: () -> ReportId) {
        val fp = ReportBuilder.fingerprint(report)
        find(report)?.let { (file, now) ->
            // Occurrences that were counted while it was on its way are a report of their own.
            if (now.count > report.count) writeWhole(file, Report.encode(now.copy(reportId = newId(), count = now.count - report.count)))
            else file.delete()
        }
        writeTries(readTries() + (fp to Tries(0, nowMs + DAY_MS)), nowMs)
    }

    fun failed(report: Report, nowMs: Long) {
        val fp = ReportBuilder.fingerprint(report)
        val all = readTries()
        val inVain = (all[fp]?.inVain ?: 0) + 1
        val delay = RETRY_MS.getOrNull(inVain - 1)
        if (delay == null) { find(report)?.first?.delete(); all.remove(fp) } else all[fp] = Tries(inVain, nowMs + delay)
        writeTries(all, nowMs)
    }

    /** The file of [report], unless it was deleted meanwhile, also when the same error made a new one since. */
    private fun find(report: Report): Pair<File, Report>? {
        val fp = ReportBuilder.fingerprint(report)
        val file = entries().find { it.fingerprint == fp }?.file ?: return null
        return ReportScrub.check(file.readText())?.takeIf { it.reportId == report.reportId }?.let { file to it }
    }

    fun clear(nowMs: Long) {
        entries().forEach { it.file.delete() }
        if (sending.exists()) writeTries(readTries(), nowMs)
    }

    companion object {
        /** After each failure in a row; the one after the last drops the report. */
        val RETRY_MS = listOf(1L, 6L, 24L).map { it * 60 * 60 * 1000 }
        const val MAX_FILES = 20
        const val MAX_NEW_PER_DAY = 5
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val KEEP_MS = 14 * DAY_MS
        private val NAME = Regex("q-([0-9]{1,15})-([0-9a-f]{16})\\.json")

        /** The file is the old or the new one, never half of it. */
        internal fun writeWhole(f: File, text: String) {
            val tmp = File(f.path + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { tmp.delete(); throw java.io.IOException("rename") }
        }
    }
}
