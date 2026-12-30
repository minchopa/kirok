package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizeStep
import io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceJobSteps
import io.github.stopthinkingman.kirok.worker.TranscribePass.Outcome

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.data.budget.BudgetDecision
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.NetworkHold
import io.github.stopthinkingman.kirok.data.budget.UploadDecision
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.util.NetworkGate
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.gemini.VocabularyMerger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * The single serial transcription queue ([TranscribeQueue.UNIQUE_NAME]). Each run drains every runnable
 * recording one at a time ([TranscribePass], with speaker separation beside it): sweep orphaned remote uploads → for each recording: budget reservation →
 * cellular size check → upload + transcribe (or resume polling) → chain [SummarizeWorker].
 *
 * Serial processing (plus a process-wide [Mutex] as a second guard against overlapping runs) removes the
 * race where parallel workers all passed the budget check before any of them booked its cost.
 */
class TranscribeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val g = context.graph

    private val notice = RunNotice { n ->
        try {
            setForeground(foregroundInfo(n))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // ForegroundServiceStartNotAllowedException etc.: continue as a normal background job.
            false
        }
    }

    private class FolderDisabled : Exception()

    /** When this run began: without the foreground service the system ends it ten minutes later ([RunRoom]). */
    private val begun = SystemClock.elapsedRealtime()
    /** The soonest that something put off for want of time may be tried again. */
    private var kickMs: Long? = null

    override suspend fun doWork(): Result = RUN_LOCK.withLock {
        val s = g.settings.current()
        // §6.4 ①: a restore is writing the DB; it re-arms the queue when it ends.
        if (s.restoreInProgress) return@withLock Result.success()
        sweepOrphanedRemoteFiles(s)
        TranscribePass(DiarizeStep.HEAVY, TranscribePass.REQUESTS, Queue()).run()
        Result.success()
    }

    private inner class Queue : TranscribePass.Env {
        override suspend fun next(attempted: Set<Long>): Long? =
            TranscribeQueue.next(g.recordings.inStates(*TranscribeQueue.RUNNABLE.toTypedArray()), attempted, System.currentTimeMillis())?.id

        override suspend fun process(id: Long, busy: () -> Boolean): Outcome {
            val rec = g.recordings.get(id) ?: return Outcome.DONE
            val settings = g.settings.current()
            return try {
                processOne(rec, settings, busy)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never let one bad recording fail the whole queue (it would be re-picked first forever).
                handleUnexpected(rec, settings, e)
            } catch (e: OutOfMemoryError) {
                // A separation may hold a whole recording in memory meanwhile, and must not be stopped by this.
                handleUnexpected(rec, settings, IllegalStateException(e))
            } finally {
                notice.transcribed()
            }
        }

        /** The service of this run is still up: transcripts without speakers go on right here. */
        override suspend fun separate() = try {
            g.separation.drain(this@TranscribeWorker, notice::separating)
        } finally {
            notice.separated()
        }

        override suspend fun putOff(outcomes: Set<Outcome>) {
            // Computed after the pass: due RETRYING rows held for Wi-Fi are QUEUED now and arm no timer (W4).
            val retryDelay = listOfNotNull(TranscribeQueue.nextRetryDelayMs(g.recordings.inStates(RecordingState.RETRYING), System.currentTimeMillis()),
                kickMs.takeIf { Outcome.DEFERRED_TIME in outcomes }).minOrNull()
            kickMs = null
            for (wake in NetworkHold.afterTranscribePass(Outcome.DEFERRED in outcomes, retryDelay)) when (wake) {
                NetworkHold.Wake.TRANSCRIBE_RETRY -> WorkScheduler.scheduleTranscribeRetry(applicationContext, maxOf(retryDelay ?: 0L, 1_000L))
                NetworkHold.Wake.TRANSCRIBE_WIFI -> WorkScheduler.scheduleTranscribeOnWifi(applicationContext, g.settings.current().wifiOnly)
                else -> Unit
            }
            if (Outcome.DEFERRED_NETWORK in outcomes) WorkScheduler.scheduleTranscribeOnConnected(applicationContext)
            if (Outcome.DEFERRED_CHARGE in outcomes) WorkScheduler.scheduleTranscribeOnCharging(applicationContext)
        }

        override suspend fun waiting(ids: Set<Long>) {
            ids.forEach { sayWaiting(it) }
            // Without the service the system would end this wait after ten minutes.
            notice.waiting(ids.size)
        }
    }

    /** Only the words: the state and, for a retry, its time stay. */
    private suspend fun sayWaiting(id: Long) {
        val row = g.recordings.get(id) ?: return
        if (row.deletedAtMs == null && TranscribeQueue.isRunnable(row) && row.stateReason != TranscribePass.WAITS) {
            g.recordings.explain(id, row.state, TranscribePass.WAITS)
        }
    }

    private suspend fun processOne(found: RecordingEntity, s: AppSettings, busy: () -> Boolean): Outcome {
        val id = found.id
        var row = found
        // Gemini and the PC before v0.15.0 kept no log of what they had sent: it is made up here, and goes on as the others do.
        val old = found.interactionId?.takeIf { !EngineRef.isRecorded(it) && EngineRef.engineOf(it) in setOf(SttEngineId.GEMINI, SttEngineId.LOCAL_COHERE) }
        if (old != null) {
            val engine = EngineRef.engineOf(old)
            g.recordings.confirmCharge(id, old, found.durationMs, BudgetGuard(s.effectiveMicrosPerMinute(engine)).estimateMicros(found.durationMs))
            if (!SendRun.adopt(id, old, audioLength(found), found.durationMs, g.engine(engine, s).modelWire, g.sends)) return needsAction(found, s, TranscribeQueue.LOST_RESPONSE)
        }
        val cut = old ?: found.interactionId?.takeIf(EngineRef::isRecorded)
        if (cut != null) {
            // The process ended with this request under way. What became of it is written down; what follows is for the run.
            if (!SendRun.settle(id, cut, g.sends, books(id, s, EngineRef.engineOf(cut)))) return needsAction(found, s, TranscribeQueue.LOST_RESPONSE)
            row = g.recordings.get(id) ?: return Outcome.DONE
        }
        if (TranscribeQueue.submissionUnknown(row)) return needsAction(row, s, TranscribeQueue.LOST_RESPONSE)
        // First of all: the engine, its limits, the budget and speaker separation all go by the length.
        val rec = TranscribeQueue.withDuration(row, ::measureDuration) { ms ->
            g.recordings.update(id) { if (it.durationMs > 0) it else it.copy(durationMs = ms) }
        }
        val named = rec.interactionId?.let(EngineRef::engineOf)?.takeIf { it == SttEngineId.ON_DEVICE || rec.interactionId.startsWith("mai:") }
        val way = SendRoute.of(id, g.sends, named ?: s.resolveEngine(rec.durationMs), cut?.let(EngineRef::engineOf), matching = rec.stateReason == MaiSplit.MATCHING)
        // Nothing is sent any more: no consent or budget is needed. Should it have to be sent again after all, that is asked then.
        if (way.route == SendRoute.FINISH) return throughSends(rec, s, way.engine!!)
        if (way.route == SendRoute.ASK) return needsAction(rec, s, TranscribeQueue.ENGINE_CHANGED)
        val engine = way.engine ?: return needsAction(rec, s, requireNotNull(s.transcribeNotReadyReason))
        if (engine != SttEngineId.ON_DEVICE && !s.consentGiven) return needsAction(rec, s, "데이터 전송 동의가 필요합니다. 앱을 열어 동의해 주세요.")
        // Remote engines need a network before any upload/budget reservation; on-device is network-independent.
        if (engine != SttEngineId.ON_DEVICE && !NetworkGate.isConnected(applicationContext)) return holdForNetwork(rec)
        if (engine == SttEngineId.ON_DEVICE && s.onDeviceChargeOnly && !io.github.stopthinkingman.kirok.util.BatteryState.isCharging(applicationContext)) {
            g.recordings.transition(rec.id, rec.state, "충전기를 연결하면 전사합니다")
            return Outcome.DEFERRED_CHARGE
        }
        val client = g.engine(engine, s)
        val resuming = rec.interactionId != null
        if (engine == SttEngineId.MAI_2_5 && resuming) {
            // Sent before v0.11.2, which kept no record of it: never again unasked.
            return needsAction(rec, s, TranscribeQueue.LOST_RESPONSE)
        }
        if (rec.durationMs > (client.caps.maxAudioMs ?: Long.MAX_VALUE)) return needsAction(rec, s, MAI_TOO_LONG)
        // A stale negative capability is refreshed by the live health check before every local POST.
        client.notReadyReason(s)?.takeUnless { it == LOCAL_DISABLED || rec.interactionId?.let { ref -> (client as? io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceEngine)?.canGoOn(ref) } == true }?.let { return needsAction(rec, s, it) }
        // Before anything is claimed: the row stays as it is, and recordings for other engines go first.
        if (engine == SttEngineId.ON_DEVICE && busy()) {
            if (DiarizeStep.HEAVY.isLocked) sayWaiting(id)
            return Outcome.WAITS_FOR_SEPARATION
        }
        if (engine != SttEngineId.ON_DEVICE) return throughSends(rec, s, engine)
        if (!resuming) {
            // B5: a restored row without its audio on this device can never be uploaded (and is never charged).
            if (io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(rec)) {
                return needsAction(rec, s, io.github.stopthinkingman.kirok.data.backup.RestoredAudio.MISSING_REASON)
            }
            if (!uploadAllowed(rec, s)) return holdForFolder(rec, s)
            // On-device transcription is free and network-independent: no Wi-Fi/cellular gate, 0-cost claim.
            val decision = g.recordings.claimUpload(id, s.monthlyBudgetMicros, 0L) ?: return Outcome.DONE
            if (decision is BudgetDecision.Exceeded) return needsAction(rec, s, decision.messageKo)
        } else {
            // Idempotent backfill: an interaction from an older run must be on the ledger exactly once.
            g.recordings.confirmCharge(id, rec.interactionId!!, rec.durationMs, 0L)
        }

        notice.transcribing(rec.displayName, onDevice = true)

        val onDeviceEta = (client as? io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceEngine)?.estimateNote(rec.durationMs)
        val listener = object : TranscribeListener {
            override suspend fun onSubmitting() {
                if (!uploadAllowed(g.recordings.get(id) ?: rec, g.settings.current())) throw FolderDisabled()
            }

            override suspend fun onInteractionCreated(interactionId: String) {
                withContext(NonCancellable) {
                    checkNotNull(g.recordings.markInteractionCreated(id, interactionId, rec.durationMs, 0L))
                }
                onDeviceEta?.let { eta -> g.recordings.update(id) { it.copy(stateReason = eta) } }
            }
        }

        val audio = AudioSource(uploadName(rec.displayName), rec.mimeType, rec.sizeBytes, open = { openAudio(rec) }, uri = rec.mediaUri)
        val options = TranscriptionOptions(
            durationMs = rec.durationMs,
            customVocabulary = vocabulary(rec, s, client.caps, none = resuming),
            diarizeMaxMs = client.caps.diarizeMaxMs,
        )
        return try {
            val transcript: Transcript = if (resuming) {
                g.recordings.transition(id, RecordingState.TRANSCRIBING, onDeviceEta) ?: return Outcome.DONE
                client.resume(rec.interactionId!!, rec.remoteFileName, listener, audio)
            } else client.transcribe(audio, options, listener)
            val note = DiarizeNotes.forRemote(engine, rec.durationMs, options.diarizeMaxMs, options.diarize, transcript.diarized)
            onTranscribed(id, transcript.copy(engine = client.modelWire, diarizeNote = transcript.diarizeNote ?: note), client)
            Outcome.DONE
        } catch (e: CancellationException) {
            throw e
        } catch (_: FolderDisabled) {
            if (resuming) needsAction(rec, s, DetectionFilter.HOLD_REASON) else holdForFolder(rec, s)
        } catch (_: io.github.stopthinkingman.kirok.network.stt.WaitForChargeException) {
            g.recordings.transition(id, RecordingState.TRANSCRIBING, "충전기를 연결하면 화자를 나눕니다. 글자 인식은 끝났습니다")
            Outcome.DEFERRED_CHARGE
        } catch (e: EngineException) {
            if (e.retryable && rec.attempts + 1 < TranscribeQueue.MAX_ATTEMPTS) {
                retry(rec, s, e.messageKo)
                Outcome.RETRY
            } else {
                reportFailure(engine, s, e)
                needsAction(rec, s, e.messageKo)
            }
        } catch (e: java.io.FileNotFoundException) {
            needsAction(rec, s, AUDIO_GONE)
        } catch (e: SecurityException) {
            needsAction(rec, s, "오디오 파일 접근 권한이 없습니다. 권한을 다시 허용해 주세요.")
        }
    }

    private suspend fun vocabulary(rec: RecordingEntity, s: AppSettings, caps: EngineCaps, none: Boolean = false): List<String> = VocabularyMerger.merge(
        rec.counterpart,
        if (caps.maxVocabulary == 0 || none) emptyList()
        else if (s.glossaryMigrated) io.github.stopthinkingman.kirok.data.glossary.GlossaryRules.vocabulary(g.glossary.all()) else s.vocabulary,
        max = caps.maxVocabulary,
    )

    /** What a run through [SendRun] is left for, when it is not a failure. */
    private class PutOff(val outcome: Outcome) : Exception()

    private fun books(id: Long, s: AppSettings, engine: SttEngineId) = object : SendRun.Books {
        override fun estimate(audioMs: Long) = BudgetGuard(s.effectiveMicrosPerMinute(engine)).estimateMicros(audioMs)
        override suspend fun close(ref: String, audioMs: Long, costMicros: Long, charge: Boolean, done: Boolean) {
            g.recordings.closeRequest(id, ref, audioMs, costMicros, charge, done)
            // The next piece has its own 48 hours.
            if (done) g.retries.clear(id)
        }
    }

    /**
     * Every engine that is not this phone: one request or many, each written down before it leaves ([SendRun]). The checks of
     * [processOne] come before every one of them, with the settings of that moment.
     */
    private suspend fun throughSends(rec: RecordingEntity, s: AppSettings, engine: SttEngineId): Outcome {
        val id = rec.id
        val client = g.engine(engine, s)
        val audioBytes = audioLength(rec)
        val rate = s.effectiveMicrosPerMinute(engine)
        val sender: Sender = when (client) {
            is GeminiEngineAdapter -> GeminiSender(client.client, kept = TranscribeQueue.heldUpload(rec),
                clean = { g.recordings.get(id)?.remoteFileName?.let { deleteRemote(id, it, s) || EngineRef.engineOf(it) != SttEngineId.GEMINI } ?: true },
                fileName = { g.recordings.get(id)?.remoteFileName })
            is BridgeLocalSttClient -> PcSender(client)
            else -> MaiSender(client)
        }
        var service = false
        val came = SystemClock.elapsedRealtime() - begun

        val env = object : SendRun.Env, SendRun.Books by books(id, s, engine) {
            override suspend fun most() = AutoSend.most(g.settings.current().autoResend)

            override suspend fun room(audioMs: Long, at: SendRun.Room) {
                if (at != SendRun.Room.LEAVE) service = notice.transcribing(rec.displayName, false)
                val need = RunRoom.needMs(engine, audioBytes, audioMs, at)
                when (RunRoom.fit(service, SystemClock.elapsedRealtime() - begun, need, came)) {
                    RunRoom.Fit.GO -> return
                    RunRoom.Fit.NEXT_RUN -> later(RunRoom.NEXT_RUN_MS)
                    RunRoom.Fit.NEVER -> {
                        if (g.retries.late(id) >= RunRoom.MAX_LATE) throw EngineException(RunRoom.STOPPED, reportCode = ReportCode.WIFI_WAIT) // a wait, no defect
                        later(RunRoom.LATER_MS)
                    }
                }
            }

            private suspend fun later(delayMs: Long): Nothing {
                kickMs = minOf(kickMs ?: delayMs, delayMs)
                g.recordings.transition(id, RecordingState.QUEUED, RunRoom.REASON, workerDeferral = true)
                g.recordings.releaseBudget(id)
                throw PutOff(Outcome.DEFERRED_TIME)
            }

            /** Too large for mobile data, or only Wi-Fi may be used: no attempt, and the Wi-Fi brings it back. */
            private suspend fun checkRoute(now: AppSettings) {
                val upload = UploadPolicy.decide(audioBytes, NetworkGate.route(applicationContext), now.cellularLimitBytes, now.wifiOnly)
                if (upload is UploadDecision.WaitForUnmetered) {
                    g.recordings.transition(id, RecordingState.QUEUED, UploadPolicy.holdReason(upload), workerDeferral = true)
                    g.recordings.releaseBudget(id)
                    throw PutOff(Outcome.DEFERRED)
                }
            }

            override suspend fun turn(leftMs: Long, say: String?) {
                val now = g.settings.current()
                if (engine == SttEngineId.MAI_2_5 && now.maiProvider != s.maiProvider || now.resolveEngine(rec.durationMs) != engine) throw EngineException(TranscribeQueue.ENGINE_CHANGED, reportCode = ReportCode.ENGINE_CHANGED)
                val row = g.recordings.get(id) ?: throw SendRun.TakenAwayException()
                if (io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(row)) {
                    throw EngineException(io.github.stopthinkingman.kirok.data.backup.RestoredAudio.MISSING_REASON, reportCode = ReportCode.AUDIO_MISSING)
                }
                if (!NetworkGate.isConnected(applicationContext)) throw PutOff(holdForNetwork(row))
                if (!uploadAllowed(row, now)) throw FolderDisabled()
                checkRoute(now)
                val decision = g.recordings.claimRest(id, now.monthlyBudgetMicros, rate, leftMs, say) ?: throw SendRun.TakenAwayException()
                if (decision is BudgetDecision.Exceeded) throw EngineException(decision.messageKo, reportCode = ReportCode.BUDGET_EXCEEDED)
                notice.transcribing(listOfNotNull(rec.displayName, say).joinToString(" · "), false)
            }

            override suspend fun book(ref: String, audioMs: Long, say: String?) = g.recordings.bookRequest(id, ref, audioMs, estimate(audioMs), say)

            override suspend fun send(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener, job: String?) =
                sender.send(audio, options, files(listener), job)

            override suspend fun result(job: String): Transcript {
                g.recordings.transition(id, RecordingState.TRANSCRIBING) ?: throw SendRun.TakenAwayException()
                notice.transcribing(rec.displayName, false)
                return sender.result(job, files(object : TranscribeListener {}))
            }

            override suspend fun recover(job: String) = sender.recover(job)

            /** What the recording has on a server is kept in its row, so that it is deleted there whatever happens here. */
            private fun files(to: TranscribeListener) = object : TranscribeListener by to {
                override suspend fun onFileUploaded(remoteFileName: String) {
                    g.recordings.update(id) { it.copy(remoteFileName = remoteFileName) }
                }
                override suspend fun onRemoteFileDeleted(remoteFileName: String) {
                    g.recordings.update(id) { if (it.remoteFileName == remoteFileName) it.copy(remoteFileName = null) else it }
                }
                override suspend fun onInteractionCreated(interactionId: String) {
                    to.onInteractionCreated(interactionId)
                    if (engine == SttEngineId.LOCAL_COHERE) onFileUploaded(interactionId)
                }
            }

            override suspend fun submitting() {
                // Preparing the audio may outlive the folder selection, the Wi-Fi and the consent.
                val latest = g.settings.current()
                if (!uploadAllowed(g.recordings.get(id) ?: rec, latest)) throw FolderDisabled()
                if (!g.bridgeSendAllowed()) throw WifiOnlyHoldException()
                if (!latest.consentGiven || engine != SttEngineId.GEMINI && engine.key !in latest.consentedEngines) throw EngineException("데이터 전송 동의가 필요합니다.", reportCode = ReportCode.NO_CONSENT)
                if (engine == SttEngineId.LOCAL_COHERE && !latest.sameBridge(s)) throw EngineException("PC 브리지 연결이 변경됐습니다. 다시 시도해 주세요.", reportCode = ReportCode.BRIDGE_CHANGED)
                checkRoute(latest)
            }

            override suspend fun pause(ms: Long) = kotlinx.coroutines.delay(ms)

            override suspend fun matching() {
                // Taken up again after a stop it may still say that it waits.
                g.recordings.transition(id, RecordingState.UPLOADING, MaiSplit.MATCHING)
                notice.matching(rec.displayName)
            }

            override fun log(line: String) { android.util.Log.i("KirokSend", line) }
        }
        val job = SendRun.Job(
            s.maiProvider.takeIf { engine == SttEngineId.MAI_2_5 },
            AudioSource(uploadName(rec.displayName), rec.mimeType, audioBytes, open = { openAudio(rec) }, uri = rec.mediaUri),
            TranscriptionOptions(rec.durationMs, vocabulary(rec, s, client.caps), diarizeMaxMs = client.caps.diarizeMaxMs),
            model = client.modelWire, engine = client.modelWire, id = engine,
        )
        return try {
            when (val r = SendRun(id, job, g.sends, g.pieces, env, g.pieceSpeakers).run()) {
                is SendRun.Result.Done -> {
                    val t = r.transcript
                    val note = DiarizeNotes.forRemote(engine, rec.durationMs, job.options.diarizeMaxMs, job.options.diarize, t.diarized)
                    onTranscribed(id, t.copy(diarizeNote = t.diarizeNote ?: note), client, fromSends = true)
                    g.recordings.get(id)?.remoteFileName?.let { deleteRemote(id, it, s) }
                    Outcome.DONE
                }
                SendRun.Result.Later -> {
                    // No attempt is counted: how often it may go out again is for the send log to say.
                    again(rec, s) { g.recordings.transition(id, RecordingState.RETRYING, AutoSend.LATER_REASON) }
                    Outcome.RETRY
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PutOff) {
            e.outcome
        } catch (_: SendRun.TakenAwayException) {
            Outcome.DONE
        } catch (_: WifiOnlyHoldException) {
            holdForWifi(rec, s)
        } catch (_: FolderDisabled) {
            holdForFolder(rec, s)
        } catch (e: EngineException) {
            // Only what costs nothing is tried again here (429, no connection), for 48 hours; the rest is up to [AutoSend].
            val row = g.recordings.get(id) ?: rec
            when {
                // The network went away under it: it goes on as soon as there is one, however long that takes.
                e.retryable && !NetworkGate.isConnected(applicationContext) -> holdForNetwork(row)
                e.retryable && g.retries.again(id, row.attempts, e) -> {
                    retry(rec, s, e.messageKo)
                    Outcome.RETRY
                }
                else -> {
                    // Once for the recording, however many pieces it went in; what goes out again by itself does not come here.
                    if (TranscribeQueue.isFailure(e, g.recordings.get(id))) reportFailure(engine, s, e)
                    needsAction(rec, s, if (e.retryable) RetryBook.gaveUp(e) else e.messageKo)
                }
            }
        } catch (e: java.io.FileNotFoundException) {
            needsAction(rec, s, AUDIO_GONE)
        } catch (e: SecurityException) {
            needsAction(rec, s, "오디오 파일 접근 권한이 없습니다. 권한을 다시 허용해 주세요.")
        }
    }

    /** One whose time has come would be picked again every second: it waits in the queue until there is a network. */
    private suspend fun holdForNetwork(rec: RecordingEntity): Outcome {
        if (rec.state == RecordingState.RETRYING || rec.state == RecordingState.UPLOADING && rec.interactionId == null) {
            // Its tries start with the shortest wait again when the network is back.
            g.recordings.transition(rec.id, RecordingState.QUEUED, "인터넷에 연결되면 전사합니다", workerDeferral = true) { it.copy(attempts = 0) }
            if (rec.interactionId == null) g.recordings.releaseBudget(rec.id)
        }
        return Outcome.DEFERRED_NETWORK
    }

    private fun openAudio(rec: RecordingEntity): java.io.InputStream =
        applicationContext.contentResolver.openInputStream(Uri.parse(rec.mediaUri)) ?: throw java.io.FileNotFoundException(rec.mediaUri)

    /** 0 when neither the container nor the platform can tell. */
    private suspend fun measureDuration(rec: RecordingEntity): Long = withContext(Dispatchers.IO) {
        io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder(applicationContext).durationMs(rec.mediaUri)
            ?: g.detector.readDurationMs(Uri.parse(rec.mediaUri))
    }

    private suspend fun audioLength(rec: RecordingEntity): Long = withContext(Dispatchers.IO) {
        AudioSource.lengthOf(
            declared = rec.sizeBytes,
            stat = { applicationContext.contentResolver.openAssetFileDescriptor(Uri.parse(rec.mediaUri), "r")?.use { it.length } ?: 0L },
            open = { openAudio(rec) },
        )
    }

    /** [fromSends]: the row is between two requests, or was never taken up again after the last. */
    private suspend fun onTranscribed(id: Long, t: Transcript, client: TranscribeEngine, fromSends: Boolean = false) {
        val silent = t.text.isBlank() && t.words.all { it.text.isBlank() }
        // v0.11.0: a transcript without speakers gets them on this phone afterwards; its summary does not wait for that.
        val separate = g.separation.automatic()
        // On-device: the checkpoint is the only copy of the transcript until this row is written.
        val saved = OnDeviceJobSteps.saveThenDrop(
            ref = g.recordings.get(id)?.interactionId,
            save = {
                if (silent) endSilent(id) else g.db.withTransaction {
                    if (fromSends) g.recordings.transition(id, RecordingState.TRANSCRIBING)
                    val row = g.recordings.transition(id, RecordingState.TRANSCRIBED, null) {
                        it.copy(
                            transcriptText = t.text,
                            transcriptJson = Json.encodeToString(Transcript.serializer(), t),
                            diarized = t.diarized,
                            interactionId = null,
                            attempts = 0,
                        )
                    }
                    if (row != null) {
                        g.separation.planInTx(id, t, separate)
                        g.recordings.releaseBudget(id)
                    }
                    row != null
                }
            },
            drop = { client.deleteRemote(it) },
        )
        if (!saved) return
        // Whichever engine it was: what was sent of the recording is of no use any more.
        g.dropSends(id)
        if (silent) return
        // v0.4.1 local voice fingerprint: after transcript save, before summary dispatch. No-op on failure/timeout.
        g.separation.nameVoices(id)
        g.separation.summaries.begin(id)
        // M2 추측 보정: glossary guesses for review only (never applied). A failure never blocks the transcript.
        try {
            g.guesses.refreshGlossary(id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Nothing was said: neither transcript nor summary, and only the user has it transcribed again. What it cost stays. */
    private suspend fun endSilent(id: Long): Boolean = g.db.withTransaction {
        val row = g.recordings.transition(id, RecordingState.SKIPPED, TranscribeQueue.NO_SPEECH) {
            it.copy(autoEligible = false, interactionId = null, attempts = 0)
        }
        if (row != null) g.recordings.releaseBudget(id)
        row != null
    }

    private suspend fun retry(rec: RecordingEntity, original: AppSettings, reason: String) = again(rec, original) {
        g.recordings.transition(rec.id, RecordingState.RETRYING, reason) { it.copy(attempts = it.attempts + 1) }
    }

    /** [wait], unless the settings name another target by now: what was on its way was not held when they changed. */
    private suspend fun again(rec: RecordingEntity, original: AppSettings, wait: suspend () -> Unit) {
        g.settings.withTranscriptionTarget { current ->
            val changed = current.sttEngine != original.sttEngine || current.maiProvider != original.maiProvider
                || current.resolveEngine(rec.durationMs) != original.resolveEngine(rec.durationMs)
            if (changed && g.recordings.get(rec.id)?.interactionId == null) {
                g.recordings.transition(rec.id, RecordingState.NEEDS_ACTION, TranscribeQueue.ENGINE_CHANGED) {
                    it.copy(autoEligible = false)
                }
                g.recordings.releaseBudget(rec.id)
                g.sends.told(rec.id)
            } else wait()
        }
    }

    /** For an error report, where a recording has failed for good. [code]: when the exception alone does not tell. */
    private fun reportFailure(engine: SttEngineId?, s: AppSettings, e: Exception, code: ReportCode? = null) {
        val (domain, model) = when (engine) {
            SttEngineId.GEMINI -> ReportDomain.TRANSCRIBE_GEMINI to s.resolvedGeminiModel.id
            SttEngineId.MAI_2_5 -> ReportDomain.TRANSCRIBE_MAI to s.resolvedMaiModel.id
            SttEngineId.LOCAL_COHERE -> ReportDomain.TRANSCRIBE_PC to null
            SttEngineId.ON_DEVICE -> ReportDomain.TRANSCRIBE_ONDEVICE to
                runCatching { g.engine(SttEngineId.ON_DEVICE, s).modelWire.removePrefix("ondevice:") }.getOrNull()
            SttEngineId.AUTO, null -> return
        }
        val f = ReportCodes.transcribe(e)
        ErrorReporter.report(domain, code ?: f.code, f.httpStatus, e, model?.let(ReportCodes::model))
    }

    private suspend fun handleUnexpected(rec: RecordingEntity, s: AppSettings, e: Exception): Outcome {
        val current = g.recordings.get(rec.id) ?: return Outcome.DONE
        val engine = current.interactionId?.let(EngineRef::engineOf) ?: s.resolveEngine(current.durationMs)
        if (TranscribeQueue.submissionUnknown(current)) {
            reportFailure(engine, s, e, ReportCode.LOST_RESPONSE)
            return needsAction(current, s, TranscribeQueue.LOST_RESPONSE)
        }
        return if (g.retries.odd(rec.id, current.attempts)) {
            retry(rec, s, "일시적 오류: ${e.javaClass.simpleName}")
            Outcome.RETRY
        } else {
            reportFailure(engine, s, e)
            needsAction(rec, s, "처리 중 오류가 반복되었습니다 (${e.javaClass.simpleName}). 다시 시도해 주세요.")
        }
    }

    /**
     * Terminal for this recording: NEEDS_ACTION, give back an unused budget reservation, and delete any
     * remote upload (exhausted retries / timeouts / failures must not leave audio on Gemini).
     */
    private suspend fun uploadAllowed(rec: RecordingEntity, s: AppSettings): Boolean =
        DetectionFilter.mayUpload(rec, g.db.watchSources().all(), s.sourcesMigrated, s.installTimestampMs)

    /**
     * Upload gate refused an auto row (folder paused/removed, cut-off moved): not an error the user must fix, so the
     * row goes back to "미처리" (SKIPPED, manual only) and the budget reservation is returned (§3.3).
     */
    private suspend fun holdForFolder(rec: RecordingEntity, s: AppSettings): Outcome {
        withContext(NonCancellable) {
            g.recordings.transition(rec.id, RecordingState.SKIPPED, DetectionFilter.HOLD_REASON) { it.copy(autoEligible = false) }
            val cur = g.recordings.get(rec.id)
            if (cur?.interactionId == null) g.recordings.releaseBudget(rec.id)
            g.sends.told(rec.id)
            g.retries.clear(rec.id)
            cur?.remoteFileName?.let { deleteRemote(rec.id, it, s) }
        }
        return Outcome.DONE
    }

    /** Refused by "Wi‑Fi에서만" in the middle of a run: waits for the Wi-Fi kick, no attempt, no notification. */
    private suspend fun holdForWifi(rec: RecordingEntity, s: AppSettings): Outcome = withContext(NonCancellable) {
        if (g.recordings.holdForWifi(rec.id) != null) return@withContext Outcome.DEFERRED
        // Deleted or put on hold meanwhile: nobody will continue with the upload.
        g.recordings.get(rec.id)?.takeIf { it.interactionId == null }?.remoteFileName?.let { deleteRemote(rec.id, it, s) }
        Outcome.DONE
    }

    private suspend fun needsAction(rec: RecordingEntity, s: AppSettings, reason: String): Outcome {
        val moved = withContext(NonCancellable) {
            val ref = g.recordings.get(rec.id)?.interactionId
            // A job that Gemini still has stays named: "다시 시도" asks for its result, which costs nothing.
            if (ref != null && (EngineRef.isRecorded(ref) || ref.startsWith("br:") || ref.startsWith("mai:")) &&
                g.sends.progress(rec.id, EngineRef.engineOf(ref))?.accepted != true) g.recordings.clearSubmission(rec.id, false)
            if (ref?.startsWith("dev:") == true) {
                runCatching { g.engine(SttEngineId.ON_DEVICE, s).deleteRemote(ref) }
                g.recordings.clearSubmission(rec.id, false)
            }
            val moved = g.recordings.transition(rec.id, RecordingState.NEEDS_ACTION, reason)
            // Only the user takes it from here, and knows of the last failure: the next try starts a new count.
            g.sends.told(rec.id)
            g.retries.clear(rec.id)
            val cur = g.recordings.get(rec.id)
            if (cur?.interactionId == null) g.recordings.releaseBudget(rec.id)
            // Without a key the DELETE cannot succeed: leave the name for the sweep once a key exists.
            cur?.remoteFileName?.let { deleteRemote(rec.id, it, s) }
            moved
        }
        // null: deleted meanwhile (tombstone) – nothing to tell the user.
        if (moved != null) Notifications.needsAction(applicationContext, rec.id, "조치 필요 · ${rec.displayName}", reason, UserRetry.offer(g, moved, s))
        return Outcome.DONE
    }

    /**
     * Keep the name on failure, including when credentials need to be restored. A file this key cannot reach
     * (404, 403) is settled: keeping its name would block every later upload of the recording.
     */
    private suspend fun deleteRemote(id: Long, remoteFileName: String, s: AppSettings): Boolean = withContext(NonCancellable) {
        val engine = EngineRef.engineOf(remoteFileName)
        if (engine == SttEngineId.GEMINI && !s.geminiConfigured ||
            engine == SttEngineId.LOCAL_COHERE && !s.bridgeConfigured) return@withContext false
        val settled = TranscribeQueue.remoteNameSettled { g.engine(engine, s).deleteRemote(remoteFileName) }
        if (settled) g.recordings.update(id) { if (it.remoteFileName == remoteFileName) it.copy(remoteFileName = null) else it }
        settled
    }

    /** Uploads left behind by earlier terminal failures whose DELETE failed (e.g. no network then). */
    private suspend fun sweepOrphanedRemoteFiles(s: AppSettings) {
        TranscribeQueue.orphanedRemoteFiles(g.recordings.withRemoteFile())
            .forEach { r -> r.remoteFileName?.let { deleteRemote(r.id, it, s) } }
    }

    private fun foregroundInfo(n: RunNotice.Notice) = ForegroundInfo(
        Notifications.PROGRESS_ID, Notifications.progress(applicationContext, n.title, n.text), Notifications.serviceType(n.media, n.data),
    )

    companion object {
        /** Second line of defence: never two transcription runs at once in this process. */
        private val RUN_LOCK = Mutex()
        internal const val AUDIO_GONE = "원본 녹음 파일을 찾을 수 없습니다(삭제 또는 이동됨)."
    }
}
