package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.BudgetDecision
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.BudgetLedger
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.repo.TombstoneStore
import io.github.stopthinkingman.kirok.data.repo.bookRequest
import io.github.stopthinkingman.kirok.data.repo.claimUpload
import io.github.stopthinkingman.kirok.data.repo.closeRequest
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.worker.RetryBook
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import java.io.File

/** The process is gone: nothing after this runs. Not an exception, so that nobody can handle it. */
internal class Death(val at: String) : Error(at)

/**
 * One recording, the real budget ledger and send log, and a server that knows which word is said in which second. What
 * [process] does is what `TranscribeWorker.throughSends` does.
 */
internal class SendWorld(val dir: File, val durationMs: Long, first: MaiProvider = MaiProvider.OPENROUTER) {
    sealed interface Reply {
        /** [speakers]: labels that mean something in this answer only. */
        data class Ok(val speakers: Boolean = false) : Reply
        data object Empty : Reply
        data class Code(val code: Int) : Reply
        data object Lost : Reply
        data object Unreadable : Reply
        /** Before anything left. */
        data object NoConnection : Reply
        data object TooLarge : Reply
    }

    class Sent(val fromMs: Long, val toMs: Long, val options: TranscriptionOptions, val atMs: Long, val to: MaiProvider)

    /** What the settings say now. A run keeps to those it began with, and compares before each request. */
    var provider = first
        private set
    var engine = SttEngineId.MAI_2_5
        private set
    private var running = first
    /** Times it was sent to an engine that is not MAI. */
    var elsewhere = 0

    var now = 1_765_000_000_000L
    val store get() = SendStore(File(dir, "sends"), { now }, { room })
    var row = RecordingEntity(
        id = 1, mediaUri = "content://media/1", displayName = "a.m4a", source = RecordingSource.VOICE,
        sizeBytes = 1000, durationMs = durationMs, dateAddedSec = 1, state = RecordingState.QUEUED,
    )
    val costs = BudgetLedgerTest.FakeStore()
    val ledger = BudgetLedger(costs)
    val rate = 1_667L
    var budget = 100_000_000L
    var terms = listOf("키록")
    var model = "mai-transcribe-2.5"
    var bytes = 1000L
    var room = Long.MAX_VALUE
    var samples = durationMs * 16
    var silent = setOf<Int>()
    var speakers: PieceSpeakers = PieceSpeakers.NONE
    var matchMs = 5_000L
    /** What the screen says while the speakers are matched, and how long that may take. */
    val matching = mutableListOf<Long>()

    /** Answers in the order of the requests; afterwards all is well. */
    val replies = ArrayDeque<Reply>()
    var otherwise: Reply = Reply.Ok()
    val sent = mutableListOf<Sent>()
    val said = mutableListOf<String?>()
    val turns = mutableListOf<Long>()
    val pauses = mutableListOf<Long>()
    /** "실패하면 한 번 더 보내기". */
    var again = true
    val retries get() = RetryBook(File(dir, "retry")) { now }
    /** What the user was told in the end: what the worker hands to the error reports. */
    val finals = mutableListOf<EngineException>()
    var plans = 0
    var transcript: Transcript? = null
    /** Called at every step that is on the disk or on the wire. */
    var step: (String) -> Unit = {}

    private val books = object : TombstoneStore {
        /** A transaction that does not come to its end leaves nothing. */
        override suspend fun <T> tx(block: suspend () -> T): T {
            val before = row to costs.rows.toList()
            try { return block() } catch (e: Throwable) { row = before.first; costs.rows.clear(); costs.rows += before.second; throw e }
        }
        override suspend fun getRaw(id: Long) = row
        override suspend fun put(e: RecordingEntity) { row = e }
        override suspend fun hasActiveUri(uri: String) = false
        override suspend fun tombstones() = emptyList<RecordingEntity>()
        override suspend fun deleteChildren(recordingId: Long) = Unit
        override suspend fun releaseBudget(recordingId: Long) = ledger.release(recordingId)
    }

    private val pieces = object : SplitPieces {
        override suspend fun plan(id: Long, source: AudioSource): SplitPlan {
            plans++
            step("plan")
            val n = SplitCuts.count(samples)
            return SplitPlan(samples, (1 until n).map { it * samples / n }, List(n) { it !in silent })
        }

        override suspend fun piece(id: Long, plan: SplitPlan, piece: Int, needed: List<Int>, source: AudioSource): AudioSource {
            if (samples != plan.samples) throw SplitPieces.ChangedException()
            return AudioSource("audio.ogg", "${plan.startMs(piece)}-${plan.endMs(piece)}", 1, { "x".byteInputStream() })
        }
    }

    private val env = object : SendRun.Env {
        override fun estimate(audioMs: Long) = BudgetGuard(rate).estimateMicros(audioMs)
        override suspend fun turn(leftMs: Long, say: String?) {
            turns += leftMs
            if (provider != running || engine != SttEngineId.MAI_2_5) throw EngineException(TranscribeQueue.ENGINE_CHANGED, reportCode = ReportCode.ENGINE_CHANGED)
            val d = books.claimUpload(1, ledger, budget, now, rate, leftMs, say) ?: throw SendRun.TakenAwayException()
            if (d is BudgetDecision.Exceeded) throw EngineException(d.messageKo, reportCode = ReportCode.BUDGET_EXCEEDED)
            step("claimed")
        }
        override suspend fun book(ref: String, audioMs: Long, say: String?): Boolean {
            said += say
            return books.bookRequest(1, ledger, ref, audioMs, estimate(audioMs), say, now).also { step("booked") }
        }
        override suspend fun close(ref: String, audioMs: Long, costMicros: Long, charge: Boolean, done: Boolean) {
            step("written")
            books.closeRequest(1, ledger, ref, audioMs, costMicros, charge, now, done)
            if (done) retries.clear(1)
            step("closed")
        }
        override suspend fun submitting() { step("submitting") }
        override suspend fun matching() { row = row.copy(state = RecordingState.UPLOADING, stateReason = MaiSplit.MATCHING) }
        override suspend fun pause(ms: Long) { pauses += ms; now += ms; step("paused") }

        override suspend fun most() = AutoSend.most(again)

        override suspend fun send(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener, job: String?): Transcript {
            val whole = audio.mimeType == "audio/mp4"
            val (from, to) = if (whole) 0L to durationMs else audio.mimeType.split('-').map { it.toLong() }.let { it[0] to it[1] }
            val reply = if (replies.firstOrNull() == Reply.TooLarge) replies.removeFirst() else null
            if (reply == Reply.TooLarge) throw TooLargeException()
            listener.onSubmitting()
            listener.onInteractionCreated("mai:theirs")
            step("recorded")
            val r = replies.removeFirstOrNull() ?: otherwise
            if (r == Reply.NoConnection) throw EngineException("MAI 서버에 연결할 수 없습니다.", true, reportCode = ReportCode.OFFLINE)
            sent += Sent(from, to, options, now, running)
            step("left")
            return when (r) {
                is Reply.Ok -> {
                    val words = words(from, to).map { (n, at) -> TranscriptWord("w$n", at - from, at - from + 400, if (r.speakers) "speaker_${n / 7 % 2 + 1}" else null) }
                    Transcript(words.joinToString(" ") { it.text }, words, r.speakers, "mai", estimate(to - from) / 2)
                }
                Reply.Empty -> if (options.mayBeEmpty) Transcript("", emptyList(), false, "mai", 0) else unreadable()
                is Reply.Code -> throw EngineException(MaiErrors.message(r.code, null, "k"), r.code == 429, MaiErrors.billing(r.code), r.code,
                    reportCode = ReportCodes.mai(r.code, provider == MaiProvider.AZURE, badAudio = false))
                Reply.Lost -> throw EngineException(MaiErrors.LOST, billing = Billing.UNKNOWN, cause = java.io.IOException("x"), reportCode = ReportCode.LOST_RESPONSE)
                Reply.Unreadable -> unreadable()
                else -> error("no")
            }
        }

        private fun unreadable(): Nothing = throw EngineException(MaiErrors.badResponse("{}", "k"), billing = Billing.UNKNOWN, code = 200,
            cause = IllegalStateException("x"), reportCode = ReportCode.BAD_RESPONSE)
    }

    /** One word every second, none of them on the edge of a second. */
    private fun words(from: Long, to: Long) = (0 until durationMs / 1000).map { it to it * 1000 + 300 }.filter { it.second in from until to }

    suspend fun process() {
        val cut = row.interactionId?.takeIf { it.startsWith(EngineRef.RECORDED) }
        if (cut == null && row.interactionId != null || TranscribeQueue.submissionUnknown(row)) return stop(TranscribeQueue.LOST_RESPONSE)
        if (cut != null && !SendRun.settle(1, cut, store, env)) return stop(TranscribeQueue.LOST_RESPONSE)
        val (route) = SendRoute.of(1, store, engine, cut = cut?.let(EngineRef::engineOf), matching = row.stateReason == MaiSplit.MATCHING)
        if (route == SendRoute.ASK) return stop(TranscribeQueue.ENGINE_CHANGED)
        if (route == SendRoute.GO && engine != SttEngineId.MAI_2_5) {
            elsewhere++
            row = row.copy(state = RecordingState.TRANSCRIBED, transcriptText = "elsewhere")
            return
        }
        running = provider
        val job = SendRun.Job(
            provider, AudioSource("a.m4a", "audio/mp4", bytes, { "x".byteInputStream() }),
            TranscriptionOptions(durationMs, terms, diarizeMaxMs = MAI_MAX_MS), model, model,
        )
        try {
            when (val r = SendRun(1, job, store, pieces, env, speakers, { now }, matchMs = { ms -> matching += ms; matchMs }).run()) {
                is SendRun.Result.Done -> {
                    step("joined")
                    if (r.transcript.text.isBlank()) {
                        row = row.copy(state = RecordingState.SKIPPED, stateReason = TranscribeQueue.NO_SPEECH, interactionId = null)
                        ledger.release(1)
                        store.delete(1)
                        return
                    }
                    transcript = r.transcript
                    row = row.copy(state = RecordingState.TRANSCRIBED, transcriptText = r.transcript.text, interactionId = null, attempts = 0)
                    ledger.release(1)
                    step("saved")
                    store.delete(1)
                }
                // The worker compares the settings here too, and stops at once. Without that nothing may go elsewhere either.
                SendRun.Result.Later -> row = row.copy(state = RecordingState.RETRYING, stateReason = AutoSend.LATER_REASON, updatedAtMs = now)
            }
        } catch (_: SendRun.TakenAwayException) {
        } catch (e: EngineException) {
            if (e.retryable && retries.again(1, row.attempts, e)) {
                row = row.copy(state = RecordingState.RETRYING, stateReason = e.messageKo, attempts = row.attempts + 1, updatedAtMs = now)
            } else { if (TranscribeQueue.isFailure(e, row)) finals += e; stop(e.messageKo) }
        }
    }

    private suspend fun stop(reason: String) {
        row = row.copy(state = RecordingState.NEEDS_ACTION, stateReason = reason, interactionId = null, updatedAtMs = now)
        ledger.release(1)
        store.told(1)
        retries.clear(1)
    }

    /** What the queue does until the recording is done or needs the user; the app starts anew after every death. */
    suspend fun drive(limit: Int = 400) {
        repeat(limit) {
            if (!TranscribeQueue.isRunnable(row)) return
            if (!TranscribeQueue.isDue(row, now)) now = TranscribeQueue.dueAtMs(row)
            try { process() } catch (_: Death) { }
        }
        error("never ends: ${row.state} ${row.stateReason}")
    }

    /** In the settings. As in the app, what waits is held first, and what is on its way is not ([held] false: a restored backup). */
    fun choose(p: MaiProvider = provider, e: SttEngineId = SttEngineId.MAI_2_5, held: Boolean = true) {
        if (held && (p != provider || e != engine)) row = TranscribeQueue.holdForEngineChange(row, now)
        provider = p
        engine = e
    }

    /** The button. */
    fun retry() {
        store.told(1)
        row = row.copy(state = RecordingState.QUEUED, attempts = 0, updatedAtMs = now)
    }

    /** How often each second of the recording has left, at most. */
    fun most(since: Int = 0): Int = sent.drop(since).flatMap { listOf(it.fromMs, it.toMs - 1) }.maxOfOrNull { at -> sent.drop(since).count { at in it.fromMs until it.toMs } } ?: 0

    /** Every word once, in order, at its own time. */
    val complete: Boolean get() = transcript?.words?.filterNot { SplitJoin.isNote(it.text) }?.map { it.text to it.startMs } == words(0, durationMs).map { (n, at) -> "w$n" to at }
    val state get() = row.state
    val reason get() = row.stateReason.orEmpty()
    val booked get() = costs.rows.filter { it.interactionId != null }
    fun whole(i: Int) = sent[i].fromMs == 0L && sent[i].toMs == durationMs
}
