package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.report.ReportCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * How long a recording has been failing in ways that cost nothing: no connection, 429, a PC that is off. [firstMs] is the first
 * failure. [spentMs] is what has passed since, added up from failure to failure, so that a clock that is set does not decide.
 * [odd]: failures nobody foresaw. [late]: runs that had no time for it.
 */
@Serializable
internal data class RetrySpan(val firstMs: Long = 0, val lastMs: Long = 0, val spentMs: Long = 0, val tries: Int = 0, val odd: Int = 0, val late: Int = 0) {
    fun failed(nowMs: Long, waitedMs: Long): RetrySpan = if (tries == 0) copy(firstMs = nowMs, lastMs = nowMs, spentMs = 0, tries = 1) else copy(
        // Set back: at least the wait has passed. Set forward, or switched off for days: that alone is no reason to give up.
        spentMs = spentMs + (if (nowMs < lastMs) waitedMs else nowMs - lastMs).coerceIn(LEAST_MS, MOST_MS), lastMs = nowMs, tries = tries + 1,
    )

    val over: Boolean get() = spentMs >= LIMIT_MS && tries >= TranscribeQueue.MAX_ATTEMPTS

    companion object {
        const val LIMIT_MS = 48 * 3_600_000L
        private const val LEAST_MS = 60_000L
        private const val MOST_MS = 6 * 3_600_000L
    }
}

/** One small file per recording (`filesDir/stt-retry/<id>`), there only while it keeps failing. Without it a failure is the first. */
internal class RetryBook(private val dir: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val json = Json { ignoreUnknownKeys = true }
    private fun file(id: Long) = File(dir, "$id")

    @Synchronized fun get(id: Long): RetrySpan = runCatching { json.decodeFromString(RetrySpan.serializer(), file(id).readText()) }.getOrDefault(RetrySpan())

    private fun put(id: Long, s: RetrySpan): Boolean = try {
        dir.mkdirs()
        val temp = File(dir, "$id.tmp")
        temp.writeText(json.encodeToString(RetrySpan.serializer(), s))
        temp.renameTo(file(id))
    } catch (_: IOException) {
        false
    }

    /** One more failure that cost nothing. True: it is tried again. [attempts]: of the row, before this one. */
    @Synchronized fun failed(id: Long, attempts: Int): Boolean {
        val s = get(id).failed(clock(), TranscribeQueue.backoffMs(attempts))
        // With no room for the file the row has to do: about as many tries as fit in the time.
        return if (put(id, s)) !s.over else attempts + 1 < WITHOUT_FILE
    }

    /** After [e], which can be tried again. What this phone could not do (its storage, the audio) does not get better by waiting for days. */
    fun again(id: Long, attempts: Int, e: EngineException): Boolean = if (here(e)) odd(id, attempts) else failed(id, attempts)

    /** One more that nobody foresaw: those end after [TranscribeQueue.MAX_ATTEMPTS]. */
    @Synchronized fun odd(id: Long, attempts: Int): Boolean {
        val s = get(id).let { it.copy(odd = it.odd + 1) }
        return (if (put(id, s)) s.odd else attempts + 1) < TranscribeQueue.MAX_ATTEMPTS
    }

    /** One more run without the time for it: how many there were. */
    @Synchronized fun late(id: Long): Int {
        val s = get(id).let { it.copy(late = it.late + 1) }
        return if (put(id, s)) s.late else Int.MAX_VALUE
    }

    @Synchronized fun clear(id: Long) { file(id).delete(); File(dir, "$id.tmp").delete() }

    fun ids(): Set<Long> = dir.list().orEmpty().mapNotNullTo(HashSet()) { it.substringBefore('.').toLongOrNull() }

    companion object {
        const val DIR = "stt-retry"
        private const val WITHOUT_FILE = 100
        private fun here(e: EngineException) = e.reportCode == ReportCode.STORE || e.reportCode == ReportCode.NO_SPACE || e.reportCode == ReportCode.CONVERT_FAILED
        /** In place of "잠시 후 자동으로 다시 시도합니다". */
        fun gaveUp(e: EngineException): String = if (here(e)) e.messageKo else (if (e.code == 429) "서버가 요청이 많다며 계속 거절했습니다." else "서버에 연결하지 못했습니다.") +
            " 48시간 동안 자동으로 다시 시도했지만 보내지 못했습니다. 연결과 설정을 확인한 뒤 다시 보내 주세요."
    }
}
