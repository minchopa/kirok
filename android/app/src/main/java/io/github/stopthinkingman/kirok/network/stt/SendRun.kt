package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.SendProgress.Event
import io.github.stopthinkingman.kirok.network.stt.SendProgress.Kind
import io.github.stopthinkingman.kirok.network.stt.SendProgress.State
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * Takes one recording to its transcript through as many requests as it needs: whole, or piece by piece. Every request is
 * booked in the database, then written down in the [store], and only then sent; its answer is written down before anything
 * else happens. So a process that dies at any point leaves enough behind to say what may be sent again.
 *
 * The same for every engine that a recording is sent to. No Android in here, and nothing about which engine it is but what
 * [Job] says: only MAI ([Job.provider]) takes a recording in pieces.
 */
internal class SendRun(
    private val id: Long,
    private val job: Job,
    private val store: SendStore,
    private val audio: SplitPieces,
    private val env: Env,
    private val speakers: PieceSpeakers = PieceSpeakers.NONE,
    private val clock: () -> Long = System::currentTimeMillis,
    private val splitMs: Long = MaiSplit.SPLIT_MS,
    private val matchMs: (Long) -> Long = PieceSpeakers::limitMs,
) {
    /** [options]: as for a request with all of it. [provider]: of MAI, null for the others. */
    class Job(
        val provider: MaiProvider?, val source: AudioSource, val options: TranscriptionOptions, val model: String, val engine: String,
        val id: SttEngineId = SttEngineId.MAI_2_5, val words: SendWords = SendWords.of(id),
    ) {
        /** What the log calls the service. */
        val to: String get() = provider?.name ?: id.name
        internal fun inPieces(failed: Boolean, splitMs: Long) = provider != null && MaiSplit.applies(provider, options.durationMs, failed, splitMs)
    }

    interface Books {
        fun estimate(audioMs: Long): Long
        /** [done]: with it the piece is finished. */
        suspend fun close(ref: String, audioMs: Long, costMicros: Long, charge: Boolean, done: Boolean = false)
    }

    interface Env : Books {
        /** Before every request, and before pieces are made: may it go on? Books [leftMs] for what is left. Throws when it may not. */
        suspend fun turn(leftMs: Long, say: String?)
        /** False: the recording was taken away meanwhile. */
        suspend fun book(ref: String, audioMs: Long, say: String?): Boolean
        /**
         * [listener]: `onSubmitting` when the audio is ready, `onInteractionCreated` right before the one request that may cost
         * something, `onAccepted` when the server has taken it on. [job]: what the request before this one was called, when this
         * one only repeats it.
         */
        suspend fun send(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener, job: String?): Transcript
        /**
         * The result of a job that a server has taken on ([State.ACCEPTED]). A failure with [Billing.UNKNOWN] is the end of the
         * job; after any other it may be asked for again.
         */
        suspend fun result(job: String): Transcript = error("no jobs")
        /** The answer to a request that got lost on its way back, when the server still has it. */
        suspend fun recover(job: String): Transcript? = null
        /** How often the same may leave without the user, by the settings of now ([AutoSend.most]). */
        suspend fun most(): Int = AutoSend.MAX
        /** Is there time for a request with [audioMs]? Throws when not. */
        suspend fun room(audioMs: Long, at: Room) {}
        /** The checks right before a request leaves; the audio is ready by then. */
        suspend fun submitting()
        suspend fun pause(ms: Long)
        /** Everything is transcribed; finding the speakers may take minutes from here. */
        suspend fun matching()
        fun log(line: String) {}
    }

    /** Before the recording is cut, before the audio of a request is made ready, and right before the request leaves. */
    enum class Room { CUT, START, LEAVE }

    sealed interface Result {
        class Done(val transcript: Transcript) : Result
        /** To be run again after [AutoSend.LATER_MS]. */
        data object Later : Result
    }

    /** The recording was deleted or taken over: nothing more to do. */
    class TakenAwayException : Exception()

    suspend fun run(): Result {
        var p = open()
        while (true) {
            val i = p.next ?: break
            val unit = p.pieces[i]
            if (unit.state == State.ACCEPTED) {
                fetch(p, i)
                continue
            }
            // Cut off after it left, and the row did not say so either.
            if (unit.state == State.SENT) unanswered(p, i, unit.last!!.ref!!)
            val again = unit.state == State.UNSURE
            if (again && AutoSend.after(unit.last?.code) == AutoSend.After.LATER) {
                val t = unit.job?.let { env.recover(it) }
                if (t != null) {
                    withContext(NonCancellable) { finish(p, i, unit.last!!.ref!!, t, null) }
                    continue
                }
            }
            val most = env.most()
            if (again) {
                if (!AutoSend.may(unit.sent, unit.last?.code, most)) throw stop(p, i, null)
                if (AutoSend.after(unit.last?.code) == AutoSend.After.LATER) {
                    if (clock() - (unit.last?.atMs ?: 0) in 0 until AutoSend.LATER_MS) return Result.Later
                } else env.pause(AutoSend.SOON_MS)
            }
            // Whatever led here: never once more than the count allows.
            if (unit.sent >= most) throw stop(p, i, null)
            val failed = again || unit.state == State.TOLD || p.head.inPieces
            if (p.plan == null && job.inPieces(failed, splitMs)) p = cut(p) else p = request(p, i, again)
        }
        return Result.Done(joined(p))
    }

    /** What there is, or a new start; [EngineException] when what there is cannot be used and has been paid for. */
    private fun open(): SendProgress {
        val found = when (val l = store.open(id, job.id)) {
            SendStore.Loaded.Missing -> return begin(head())
            is SendStore.Loaded.Broken -> throw EngineException(MaiSplit.UNREADABLE, cause = l.cause, reportCode = ReportCode.STORE)
            is SendStore.Loaded.Found -> l.progress
        }
        // It died before the row could say so. Whatever has changed since, it is for the user to send it again.
        found.next?.let { found.pieces[it].refused }?.let {
            throw EngineException(job.words.refused(it), code = it, reportCode = reportCode(it, found.sentTo?.takeIf(String::isNotEmpty) ?: job.to))
        }
        if (found.accepted) return found
        if (found.next != null && found.sentTo != null && found.sentTo != job.to) throw EngineException(TranscribeQueue.ENGINE_CHANGED, reportCode = ReportCode.ENGINE_CHANGED)
        val h = found.head
        val sound = h.bytes == job.source.sizeBytes && h.durationMs == job.options.durationMs
        return when {
            // Nothing left to send: it only has to be put together.
            found.next == null -> found
            // Refused before (a wrong key, a term): nothing holds it to the terms and the model of then.
            sound && found.untouched && (h.terms != job.options.customVocabulary || h.model != job.model) ->
                begin(h.copy(terms = job.options.customVocabulary, model = job.model), found)
            // Whole, there is nothing of another model that this one would be joined with.
            sound && (h.model == job.model || h.plan == null) -> found
            else -> startOver(found)
        }
    }

    private fun head() = SendHead(bytes = job.source.sizeBytes, durationMs = job.options.durationMs, model = job.model, terms = job.options.customVocabulary)

    /**
     * Only while no piece of it is done. How often it has left stays with it. [e]: the same file gave other samples this time;
     * without it the user has changed the model or the recording.
     */
    private fun startOver(p: SendProgress, e: SplitPieces.ChangedException? = null): SendProgress {
        if (p.done > 0) throw EngineException(MaiSplit.changed(p.done), cause = e,
            reportCode = if (e == null) ReportCode.ENGINE_CHANGED else ReportCode.CONVERT_FAILED)
        return begin(head().copy(sent = p.pieces.maxOf { it.sent }, inPieces = p.head.inPieces || p.plan != null || p.pieces.any { it.last != null }), p)
    }

    private suspend fun cut(p: SendProgress): SendProgress {
        env.room(job.options.durationMs, Room.CUT)
        env.turn(job.options.durationMs, MaiSplit.PREPARING)
        val plan = audio.plan(id, job.source)
        return begin(p.head.copy(model = job.model, sent = p.pieces.single().sent, plan = plan, inPieces = true), p)
    }

    /** What to go on with: [p], unless the recording has to be cut after all. */
    private suspend fun request(p: SendProgress, i: Int, again: Boolean): SendProgress {
        val plan = p.plan
        val ms = p.ms(i)
        val said = listOfNotNull(MaiSplit.AGAIN.takeIf { again || p.pieces[i].sent > 0 }, plan?.let { MaiSplit.progress(i, it.count) }).joinToString(" · ").ifEmpty { null }
        env.room(ms, Room.START)
        env.turn(p.pieces.indices.sumOf { if (p.pieces[it].state == State.DONE) 0L else p.ms(it) }, said)
        val source = if (plan == null) job.source else try {
            audio.piece(id, plan, i, p.pieces.indices.filter { p.pieces[it].state != State.DONE }, job.source)
        } catch (e: SplitPieces.ChangedException) {
            startOver(p, e)
            // Nothing was done: the file says so now, and the queue takes it up again.
            throw EngineException(AudioPreparer.FAILED, retryable = true, cause = e, reportCode = ReportCode.CONVERT_FAILED)
        }
        // The whole recording decides whether speakers are asked for, not the length of a piece.
        val options = job.options.copy(customVocabulary = p.head.terms).let {
            if (plan == null) it.copy(mayBeEmpty = true) else it.copy(durationMs = ms, diarizeMaxMs = if (it.diarize) null else 0, mayBeEmpty = true)
        }
        val ref = EngineRef.recorded(job.id) + UUID.randomUUID()
        val before = p.pieces[i].job.takeIf { again }
        val estimate = env.estimate(ms)
        var booked = false
        var left = false
        var start = 0L
        val listener = object : TranscribeListener {
            override suspend fun onSubmitting() {
                env.room(ms, Room.LEAVE)
                env.submitting()
                // Switched off while it waited or was made ready.
                if (p.pieces[i].sent >= env.most()) throw stop(p, i, null)
            }
            override suspend fun onInteractionCreated(interactionId: String) = withContext(NonCancellable) {
                if (!env.book(ref, ms, said)) throw TakenAwayException()
                booked = true
                write(p, Event(Kind.SEND, i, ref, to = job.to, job = interactionId.takeIf { job.id == SttEngineId.LOCAL_COHERE }), MaiSplit.NOT_SENT)
                left = true
                start = System.nanoTime()
            }
            override suspend fun onNotSubmitted() = withContext(NonCancellable) {
                if (!left) return@withContext
                write(p, Event(Kind.REFUSED, i, ref))
                env.close(ref, ms, 0, charge = false)
                left = false
                booked = false
            }
            override suspend fun onAccepted(job: String) = withContext(NonCancellable) {
                try { write(p, Event(Kind.ACCEPTED, i, ref, job = job)) } catch (e: EngineException) {
                    throw EngineException(e.messageKo, billing = Billing.UNKNOWN, code = 200, cause = e, reportCode = e.reportCode)
                }
            }
        }
        fun took() = (System.nanoTime() - start) / 1_000_000
        fun log(code: Int?) = env.log("piece ${i + 1}/${plan?.count ?: 1} try ${p.pieces[i].sent} code ${code ?: 0} ms ${took()}")
        val t = try {
            env.send(source, options, listener, before)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TooLargeException) {
            // Nothing has left. Azure keeps to one request at first, and a short one is not cut.
            if (plan != null || job.provider != MaiProvider.OPENROUTER || !job.inPieces(failed = true, splitMs)) throw e
            return begin(p.head.copy(sent = p.pieces[i].sent, inPieces = true), p)
        } catch (e: Exception) {
            withContext(NonCancellable) {
                val x = e as? EngineException
                if (p.pieces[i].state == State.ACCEPTED) unfinished(p, i, e)
                if (!left) {
                    if (booked) env.close(ref, ms, 0, charge = false)
                } else if (e is WifiOnlyHoldException || x?.billing == Billing.NOT_BILLED) {
                    log(x?.code)
                    // Nothing to hear in it: that is what the server says too, only as an error.
                    if (plan != null && !plan.sound[i] && x?.code in EMPTY_CODES) {
                        write(p, Event(Kind.DONE, i, ref, code = x?.code, ms = took(), text = "", words = emptyList(), costMicros = 0, free = true))
                        env.close(ref, ms, 0, charge = false, done = true)
                        return@withContext
                    }
                    // One that is tried again by itself is no refusal for good, whatever its number (the PC answers 503).
                    write(p, Event(Kind.REFUSED, i, ref, code = x?.code?.takeUnless { x.retryable }, ms = took()))
                    env.close(ref, ms, 0, charge = false)
                } else {
                    log(x?.code)
                    write(p, Event(Kind.UNSURE, i, ref, code = x?.code, ms = took()))
                    env.close(ref, ms, estimate, charge = true)
                    // Again as the count allows; the loop sees to it.
                    if (AutoSend.may(p.pieces[i].sent, x?.code, env.most())) return@withContext
                    throw stop(p, i, x)
                }
                throw e
            }
            return p
        }
        withContext(NonCancellable) {
            log(200)
            finish(p, i, ref, t, took())
        }
        return p
    }

    private suspend fun finish(p: SendProgress, i: Int, ref: String, t: Transcript, tookMs: Long?) {
        val ms = p.ms(i)
        val cost = t.usageMicros ?: env.estimate(ms)
        try {
            write(p, Event(Kind.DONE, i, ref, code = 200, ms = tookMs, text = t.text, words = t.words, costMicros = t.usageMicros))
        } catch (e: EngineException) {
            // A job can be asked for its result again.
            if (p.pieces[i].state == State.ACCEPTED) throw EngineException(MaiSplit.NOT_SAVED, cause = e, reportCode = e.reportCode)
            env.close(ref, ms, cost, charge = true)
            throw EngineException(MaiSplit.NOT_SAVED, billing = Billing.UNKNOWN, code = 200, cause = e, reportCode = e.reportCode)
        }
        env.close(ref, ms, cost, charge = true, done = true)
    }

    private suspend fun fetch(p: SendProgress, i: Int) {
        val unit = p.pieces[i]
        val t = try { env.result(unit.job!!) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            withContext(NonCancellable) { unfinished(p, i, e) }
        }
        withContext(NonCancellable) { finish(p, i, unit.last!!.ref!!, t, null) }
    }

    /** Asking for the result failed. Only the end of the job itself is written down; it was at work, so nothing is sent unasked. */
    private suspend fun unfinished(p: SendProgress, i: Int, e: Exception): Nothing {
        val x = e as? EngineException
        if (x?.billing != Billing.UNKNOWN) throw e
        val ref = p.pieces[i].last!!.ref!!
        write(p, Event(Kind.UNSURE, i, ref, code = x.code ?: 200))
        env.close(ref, p.ms(i), env.estimate(p.ms(i)), charge = true)
        throw stop(p, i, x)
    }

    private fun write(p: SendProgress, e: Event, failed: String = MaiSplit.NOT_SAVED) = try { store.append(id, p, e, job.id) } catch (x: IOException) {
        throw EngineException(failed, cause = x, reportCode = store.reportCode())
    }

    /** Always before a request. [from]: what the new file takes the place of. */
    private fun begin(head: SendHead, from: SendProgress? = null): SendProgress = try { store.start(id, head.copy(to = from?.sentTo), job.id) } catch (x: IOException) {
        throw EngineException(MaiSplit.NOT_SENT, retryable = true, cause = x, reportCode = store.reportCode())
    }

    private suspend fun unanswered(p: SendProgress, i: Int, ref: String) = withContext(NonCancellable) {
        write(p, Event(Kind.UNSURE, i, ref))
        env.close(ref, p.ms(i), env.estimate(p.ms(i)), charge = true)
    }

    /** The words for a request that may have been paid for and does not go out again by itself. [e]: what was just said about it. */
    private fun stop(p: SendProgress, i: Int, e: EngineException?): EngineException {
        val code = p.pieces[i].last?.code
        val text = e?.messageKo ?: when (code) {
            null -> job.words.lost
            in 200..299 -> job.words.unreadable
            else -> job.words.unanswered(code)
        }
        val next = p.plan?.let { MaiSplit.onlyTheRest(i, it.count) }
            ?: MaiSplit.IN_PIECES_NEXT.takeIf { job.inPieces(failed = true, splitMs) }
        return EngineException(if (next == null) text else MaiErrors.withNext(text, next), billing = Billing.UNKNOWN, code = code,
            cause = e, reportCode = e?.reportCode ?: reportCode(code))
    }

    /** For what only the log still knows: the process ended before it could be said. [to]: the service that answered. */
    private fun reportCode(code: Int?, to: String = job.to): ReportCode = when (code) {
        null -> ReportCode.LOST_RESPONSE
        in 200..299 -> ReportCode.BAD_RESPONSE
        else -> if (job.provider == null) ReportCodes.http(code) else ReportCodes.mai(code, to == MaiProvider.AZURE.name, badAudio = false)
    }

    private suspend fun joined(p: SendProgress): Transcript {
        val results = p.pieces.map { it.last!! }
        val cost = p.pieces.indices.sumOf { results[it].costMicros ?: env.estimate(p.ms(it)) }
        val plan = p.plan ?: return results.single().let { r ->
            Transcript(r.text.orEmpty(), r.words.orEmpty(), r.words.orEmpty().any { it.speaker != null }, job.engine, r.costMicros)
        }
        val parts = results.mapIndexed { i, r -> SplitJoin.Part(plan.startMs(i), plan.endMs(i), plan.sound[i], r.text.orEmpty(), r.words.orEmpty()) }
        val spoken = parts.any { part -> part.words.any { it.speaker != null } }
        val found = when {
            !SplitJoin.needsMatch(parts) -> parts.map { part -> part.words.map { it.speaker } }
            p.matches >= PieceSpeakers.TRIES -> null
            else -> {
                // Everything is paid for by now: without room for this line it is better to leave the speakers out.
                val noted = try { write(p, Event(Kind.MATCH)); true } catch (_: EngineException) { false }
                if (noted) {
                    env.matching()
                    PieceSpeakers.within(speakers, id, parts.map { SpeakerPiece(it.startMs, it.endMs, it.words) }, matchMs(parts.last().endMs))
                } else null
            }
        }
        // Not a word in any of them: as one that went whole and came back empty.
        val t = SplitJoin.join(parts, found, job.engine, cost) ?: return Transcript("", emptyList(), false, job.engine, cost)
        return if (spoken && !t.diarized) t.copy(diarizeNote = MaiSplit.NOT_MATCHED) else t
    }

    companion object {
        /** How the server may refuse a piece without anything to hear. */
        val EMPTY_CODES = setOf(400, 422)

        /**
         * What a row that names a request says after its process died. The charge is put right; true: the run may go on from
         * the [store]. False: nothing is known of the request ([SendStore.Loaded.Missing] or unreadable).
         */
        suspend fun settle(id: Long, ref: String, store: SendStore, books: Books): Boolean {
            val p = (store.open(id, EngineRef.engineOf(ref)) as? SendStore.Loaded.Found)?.progress ?: return false
            val e = p.outcome(ref)
            val ms = e?.let { p.ms(it.piece) } ?: 0L
            when (e?.kind) {
                // Its line was never written, so it never left; or it was refused.
                null, Kind.REFUSED -> books.close(ref, ms, 0, charge = false)
                // Still at work, and its charge stands.
                Kind.ACCEPTED -> Unit
                Kind.DONE -> books.close(ref, ms, e.costMicros ?: books.estimate(ms), charge = !e.free, done = true)
                else -> books.close(ref, ms, books.estimate(ms), charge = true)
            }
            return true
        }

        /**
         * A request of a version that did not write it down (Gemini and the PC before v0.15.0), as it would stand in the log now.
         * [ref] is what the row and the budget know it by. False: it cannot be written.
         */
        fun adopt(id: Long, ref: String, bytes: Long, durationMs: Long, model: String, store: SendStore): Boolean {
            val engine = EngineRef.engineOf(ref)
            if (engine !in setOf(SttEngineId.GEMINI, SttEngineId.LOCAL_COHERE)) return false
            // Gemini had taken it on, or there would be no name for it. Without that line it would read as an answer that got lost.
            val taken = Event(Kind.ACCEPTED, 0, ref, job = ref).takeIf { engine == SttEngineId.GEMINI }
            return try {
                val p = store.progress(id, engine)
                val known = p?.outcome(ref)
                if (known == null) store.start(id, SendHead(bytes = bytes, durationMs = durationMs, model = model, terms = emptyList()), engine,
                    listOfNotNull(Event(Kind.SEND, 0, ref, to = engine.name, job = ref), taken))
                else if (taken != null && known.kind == Kind.SEND) store.append(id, p, taken, engine)
                true
            } catch (_: IOException) {
                false
            }
        }
    }
}

/** What is said about a request that failed, in the name of its engine. */
internal interface SendWords {
    val lost: String
    val unreadable: String
    fun unanswered(code: Int): String
    fun refused(code: Int): String

    private object Mai : SendWords {
        override val lost get() = MaiErrors.LOST
        override val unreadable get() = "${MaiErrors.BAD_RESPONSE} ${MaiErrors.BILLED}"
        override fun unanswered(code: Int) = MaiErrors.unanswered(code)
        override fun refused(code: Int) = MaiErrors.message(code, null, "")
    }

    private class Plain(private val name: String, private val cost: String) : SendWords {
        override val lost get() = "${name}의 응답을 받지 못했습니다.$cost 확인 후 다시 시도해 주세요."
        override val unreadable get() = "${name}가 보낸 전사 결과를 읽을 수 없습니다.$cost 확인 후 다시 시도해 주세요."
        override fun unanswered(code: Int) = "$name 전사가 처리 중에 실패했습니다 ($code).$cost 확인 후 다시 시도해 주세요."
        override fun refused(code: Int) = "${name}가 전사 요청을 거절했습니다 ($code). 설정을 확인해 주세요."
    }

    companion object {
        val GEMINI: SendWords = Plain("Gemini", " 요금이 청구됐을 수 있습니다.")
        val PC: SendWords = Plain("PC", "")
        fun of(engine: SttEngineId): SendWords = when (engine) {
            SttEngineId.GEMINI -> GEMINI
            SttEngineId.LOCAL_COHERE -> PC
            else -> Mai
        }
    }
}
