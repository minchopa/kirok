package io.github.stopthinkingman.kirok.data.diarize

import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.data.backup.long
import io.github.stopthinkingman.kirok.data.db.DiarizeJobEntity
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.util.Hashing
import java.util.concurrent.ConcurrentHashMap

enum class DiarizeState {
    WAIT_MODEL, WAIT_CHARGE, WAIT_FOREGROUND, QUEUED, RUNNING, DONE, SKIPPED, FAILED;

    val finished: Boolean get() = this == DONE || this == SKIPPED || this == FAILED
    val waiting: Boolean get() = this == WAIT_CHARGE || this == WAIT_FOREGROUND || this == QUEUED

    companion object {
        fun of(v: String?): DiarizeState = entries.firstOrNull { it.name == v } ?: FAILED
    }
}

/** Why a job waits, was left out or failed. Stored by name; [text] is what the transcript screen says. */
enum class DiarizeReason(val text: String) {
    NO_MODEL("화자 분리 모델이 없어 화자 분리를 건너뛰었습니다"),
    TOO_LONG("녹음이 너무 길어 화자 분리를 건너뛰었습니다"),
    NO_MEMORY("메모리가 부족해 화자 분리를 건너뛰었습니다"),
    NO_SPACE("저장 공간이 부족해 화자 분리를 건너뛰었습니다"),
    NO_SPEAKERS("화자를 구분하지 못했습니다"),
    FAILED("화자 분리 중 오류가 나서 건너뛰었습니다"),
    NO_AUDIO("원본 녹음이 없어 화자 분리를 할 수 없습니다"),
    TRANSCRIPT_CHANGED("전사가 바뀌어 화자 분리 결과를 쓰지 않았습니다"),
    HAS_NAMES("직접 지정한 화자가 있어 자동으로 나누지 않았습니다"),
    OFF("이 기기에서 화자 분리가 꺼져 있습니다"),
    CANCELLED("화자 분리가 취소되었습니다"),
    INTERRUPTED("화자 분리가 여러 번 중단되었습니다"),
    TIME_LIMIT("하루 처리 시간이 다 되어 화자 분리를 멈췄습니다"),
    ;

    companion object {
        fun of(v: String?): DiarizeReason? = entries.firstOrNull { it.name == v }
    }
}

/** Which transcript a job was made for: the number of words and all their times. */
object TranscriptKey {
    fun of(t: Transcript): String =
        "${t.words.size}:" + Hashing.sha256Hex(t.words.joinToString(",") { "${it.startMs}-${it.endMs}" }).take(32)
}

/**
 * `diarize_jobs`: what each recording's speaker separation is doing and whether its summary still waits for it.
 *
 * QUEUED → RUNNING → DONE | SKIPPED | FAILED, with WAIT_* → QUEUED once the condition may be met. The row says RUNNING
 * for as long as the process lives or died, so "really running" is known only in this process: [claim] hands out a
 * [Run], and nothing is written for a run that is no longer the current one (a new transcript, another press).
 *
 * Every function is one transaction, or joins the caller's.
 */
class DiarizeJobs(private val sql: BackupSql, private val clock: () -> Long = System::currentTimeMillis) {
    class Run internal constructor(val recordingId: Long, val manual: Boolean, val people: Int = 0)

    private val running = ConcurrentHashMap<Long, Run>()

    fun isRunning(recordingId: Long): Boolean = running.containsKey(recordingId)

    fun get(recordingId: Long): DiarizeJobEntity? =
        sql.query("SELECT * FROM diarize_jobs WHERE recordingId = ?", listOf(recordingId)).firstOrNull()?.let(::row)

    // ---- a new transcript, or the button

    /** Replaces whatever an earlier transcript of the recording left. [holdUntilMs]: the summary waits, at the latest until then. */
    fun put(recordingId: Long, key: String, state: DiarizeState, reason: DiarizeReason? = null, holdUntilMs: Long? = null) = sql.tx {
        remove(recordingId)
        val now = clock()
        sql.exec(
            "INSERT INTO diarize_jobs (recordingId, state, attempts, reason, manual, transcriptKey, holdSummary, summaryReleased, holdUntilMs, createdAtMs, updatedAtMs) " +
                "VALUES (?, ?, 0, ?, 0, ?, ?, 0, ?, ?, ?)",
            listOf(recordingId, state.name, reason?.name, key, if (holdUntilMs != null) 1L else 0L, holdUntilMs, now, now),
        )
    }

    fun remove(recordingId: Long) = sql.tx {
        running.remove(recordingId)
        sql.exec("DELETE FROM diarize_jobs WHERE recordingId = ?", listOf(recordingId))
    }

    /** The user pressed "화자 분리 실행": attempts start again, a summary that still waits keeps waiting. False: running already. */
    fun request(recordingId: Long, key: String): Boolean = sql.tx {
        if (isRunning(recordingId)) return@tx false
        val now = clock()
        if (get(recordingId) == null) put(recordingId, key, DiarizeState.QUEUED)
        sql.exec(
            "UPDATE diarize_jobs SET state = 'QUEUED', attempts = 0, reason = NULL, manual = 1, people = 0, transcriptKey = ?, updatedAtMs = ? WHERE recordingId = ?",
            listOf(key, now, recordingId),
        )
        true
    }

    /**
     * "다시 나누기" with [people]. The number is in the row, so it outlives a wait, a killed process and a restart. False:
     * a separation of this recording is waiting or running. Nothing the last one found is touched before the new result.
     */
    fun requestAgain(recordingId: Long, key: String, people: Int): Boolean = sql.tx {
        require(people in PEOPLE)
        val job = get(recordingId)
        if (isRunning(recordingId) || job != null && !DiarizeState.of(job.state).finished) return@tx false
        if (job == null) put(recordingId, key, DiarizeState.QUEUED)
        sql.exec(
            "UPDATE diarize_jobs SET state = 'QUEUED', attempts = 0, reason = NULL, manual = 1, people = ?, transcriptKey = ?, updatedAtMs = ? WHERE recordingId = ?",
            listOf(people.toLong(), key, clock(), recordingId),
        )
        true
    }

    // ---- running

    /** Oldest job that may start. */
    fun nextQueued(): Long? = sql.long(
        "SELECT j.recordingId FROM diarize_jobs j JOIN recordings r ON r.id = j.recordingId " +
            "WHERE j.state = 'QUEUED' AND r.deletedAtMs IS NULL ORDER BY j.manual DESC, j.createdAtMs, j.recordingId LIMIT 1",
    )

    /**
     * A job that cannot start now, or will not at all. [seen]: the job this was decided for. False, and nothing is written:
     * it is not queued any more, or the user has asked for something else meanwhile, which needs a decision of its own.
     */
    fun leaveQueue(recordingId: Long, state: DiarizeState, reason: DiarizeReason?, seen: DiarizeJobEntity? = null): Boolean = sql.tx {
        val now = get(recordingId)?.takeIf { it.state == DiarizeState.QUEUED.name } ?: return@tx false
        fun asked(j: DiarizeJobEntity) = listOf(j.manual, j.people, j.transcriptKey, j.updatedAtMs)
        if (seen != null && asked(now) != asked(seen)) return@tx false
        sql.exec("UPDATE diarize_jobs SET state = ?, reason = ?, updatedAtMs = ? WHERE recordingId = ?", listOf(state.name, reason?.name, clock(), recordingId))
        true
    }

    /** Counts an attempt and starts. Null: not queued (any more), or [MAX_ATTEMPTS] are used up, which ends the job. */
    fun claim(recordingId: Long): Run? {
        val job = get(recordingId) ?: return null
        val run = Run(recordingId, job.manual, job.people)
        // Before the row says RUNNING: the start-up repair must never find it without its run.
        if (running.putIfAbsent(recordingId, run) != null) return null
        var ok = false
        try {
            ok = sql.tx {
                val cur = get(recordingId)
                when {
                    cur == null || cur.state != DiarizeState.QUEUED.name -> false
                    cur.attempts >= MAX_ATTEMPTS -> {
                        leaveQueue(recordingId, DiarizeState.FAILED, DiarizeReason.INTERRUPTED); false
                    }
                    else -> {
                        sql.exec(
                            "UPDATE diarize_jobs SET state = 'RUNNING', attempts = attempts + 1, reason = NULL, updatedAtMs = ? WHERE recordingId = ?",
                            listOf(clock(), recordingId),
                        )
                        true
                    }
                }
            }
        } finally {
            if (!ok) running.remove(recordingId, run)
        }
        return run.takeIf { ok }
    }

    /** The job of [run], as long as it is the current run. */
    fun current(run: Run): DiarizeJobEntity? =
        get(run.recordingId)?.takeIf { running[run.recordingId] === run && it.state == DiarizeState.RUNNING.name }

    /** Ends [run]. [speakersRev]: for DONE, the transcript revision that carries the new speakers. */
    fun settle(run: Run, state: DiarizeState, reason: DiarizeReason? = null, speakersRev: Int? = null): Boolean = sql.tx {
        if (current(run) == null) return@tx false
        sql.exec(
            "UPDATE diarize_jobs SET state = ?, reason = ?, speakersRev = COALESCE(?, speakersRev), updatedAtMs = ? WHERE recordingId = ?",
            listOf(state.name, reason?.name, speakersRev?.toLong(), clock(), run.recordingId),
        )
        true
    }

    /**
     * [run] was stopped from outside. It starts over later unless the attempts are used up; [free]: we stopped it
     * ourselves (a restore), so the attempt does not count. Returns whether it is queued again.
     */
    fun interrupted(run: Run, free: Boolean): Boolean = sql.tx {
        val job = current(run) ?: return@tx false
        requeue(job, if (free) job.attempts - 1 else job.attempts)
    }

    /** The run is over and everything after it too. */
    fun release(run: Run) { running.remove(run.recordingId, run) }

    private fun requeue(job: DiarizeJobEntity, attempts: Int): Boolean {
        val again = attempts < MAX_ATTEMPTS
        sql.exec(
            "UPDATE diarize_jobs SET state = ?, reason = ?, attempts = ?, updatedAtMs = ? WHERE recordingId = ?",
            listOf(if (again) "QUEUED" else "FAILED", if (again) null else DiarizeReason.INTERRUPTED.name, attempts.toLong(), clock(), job.recordingId),
        )
        return again
    }

    /** RUNNING rows whose process died. Safe at any time: a job running in this process is left alone. */
    fun repair() = sql.tx {
        jobs("state = 'RUNNING'").filterNot { isRunning(it.recordingId) }.forEach { requeue(it, it.attempts) }
    }

    /** Jobs waiting in one of [states] are queued again; returns them. Two callers never get the same job. */
    fun wake(vararg states: DiarizeState): List<Long> = sql.tx {
        val names = states.map { it.name }
        val ph = names.joinToString(",") { "?" }
        val ids = jobs("state IN ($ph)", names).map { it.recordingId }
        sql.exec("UPDATE diarize_jobs SET state = 'QUEUED', reason = NULL, updatedAtMs = ? WHERE state IN ($ph)", listOf<Any?>(clock()) + names)
        ids
    }

    fun queued(): List<Long> = jobs("state = 'QUEUED'").map { it.recordingId }

    // ---- the summary that waits

    fun holdsSummary(recordingId: Long): Boolean = get(recordingId)?.let { it.holdSummary && !it.summaryReleased } == true

    /** Lets the summary go. True for exactly one caller; a deleted recording keeps its hold (the deletion may be undone). */
    fun releaseHold(recordingId: Long): Boolean = sql.tx {
        val alive = (sql.long("SELECT COUNT(*) FROM recordings WHERE id = ? AND deletedAtMs IS NULL", listOf(recordingId)) ?: 0L) > 0L
        if (!alive || !holdsSummary(recordingId)) return@tx false
        sql.exec("UPDATE diarize_jobs SET summaryReleased = 1 WHERE recordingId = ?", listOf(recordingId))
        true
    }

    /** Summaries that waited long enough, or for a job that is over. A job at its very end releases its own. */
    fun dueHolds(nowMs: Long = clock()): List<Long> = holds().filter { j ->
        val state = DiarizeState.of(j.state)
        (j.holdUntilMs ?: 0L) <= nowMs ||
            (!isRunning(j.recordingId) && (state.finished || state == DiarizeState.WAIT_MODEL)) ||
            (state.waiting && j.createdAtMs + START_WAIT_MS <= nowMs)
    }.map { it.recordingId }

    /** Summaries still waiting. */
    fun holds(): List<DiarizeJobEntity> = jobs("holdSummary = 1 AND summaryReleased = 0")

    /** Released, but the summary has not started: its work request may have been lost with the process. */
    fun releasedNotStarted(): List<Long> = sql.query(
        "SELECT j.recordingId AS id FROM diarize_jobs j JOIN recordings r ON r.id = j.recordingId " +
            "WHERE j.holdSummary = 1 AND j.summaryReleased = 1 AND r.state IN ('TRANSCRIBED', 'SUMMARY_PENDING') AND r.deletedAtMs IS NULL",
    ).map { (it["id"] as Number).toLong() }

    private fun jobs(where: String, args: List<Any?> = emptyList()): List<DiarizeJobEntity> =
        sql.query("SELECT * FROM diarize_jobs WHERE $where ORDER BY createdAtMs, recordingId", args).map(::row)

    companion object {
        const val MAX_ATTEMPTS = 2
        /** A job that has not started this long after the transcript lets the summary go first. */
        const val START_WAIT_MS = 30L * 60_000

        /** How many people the user may ask for. The setting for every recording keeps its own range (2..6). */
        val PEOPLE = 2..8

        private fun row(r: SqlRow) = DiarizeJobEntity(
            recordingId = (r["recordingId"] as Number).toLong(),
            state = r["state"] as String,
            attempts = (r["attempts"] as Number).toInt(),
            reason = r["reason"] as? String,
            manual = (r["manual"] as Number).toLong() != 0L,
            transcriptKey = r["transcriptKey"] as? String,
            holdSummary = (r["holdSummary"] as Number).toLong() != 0L,
            summaryReleased = (r["summaryReleased"] as Number).toLong() != 0L,
            holdUntilMs = (r["holdUntilMs"] as? Number)?.toLong(),
            createdAtMs = (r["createdAtMs"] as Number).toLong(),
            people = (r["people"] as Number).toInt(),
            speakersRev = (r["speakersRev"] as? Number)?.toInt(),
            updatedAtMs = (r["updatedAtMs"] as Number).toLong(),
        )
    }
}
