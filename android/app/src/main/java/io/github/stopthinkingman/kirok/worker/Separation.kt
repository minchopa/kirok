package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain
import io.github.stopthinkingman.kirok.report.ReportStage
import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkInfo
import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.backup.RestoredAudio
import io.github.stopthinkingman.kirok.data.backup.RoomBackupSql
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.RoomTx
import io.github.stopthinkingman.kirok.data.diarize.DiarizeApply
import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.data.diarize.DiarizeState
import io.github.stopthinkingman.kirok.data.diarize.SpeakerIds
import io.github.stopthinkingman.kirok.data.diarize.TranscriptKey
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.summaries.SummaryStart
import io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizeStep
import io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceDiarizer
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
import io.github.stopthinkingman.kirok.network.stt.ondevice.PostDiarizer
import io.github.stopthinkingman.kirok.ui.detail.SeparationRules
import io.github.stopthinkingman.kirok.util.BatteryState
import io.github.stopthinkingman.kirok.voice.PieceVoices
import io.github.stopthinkingman.kirok.voice.VoiceDiag
import io.github.stopthinkingman.kirok.voice.VoiceEmbedder
import io.github.stopthinkingman.kirok.voice.VoiceFail
import io.github.stopthinkingman.kirok.voice.VoiceModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.io.File

/** Restores that stopped the works. A short one is over before the native call of a stopped separation returns, so "is one running" does not tell. */
internal class RestorePauses {
    private val count = java.util.concurrent.atomic.AtomicInteger()
    fun pause() { count.incrementAndGet() }
    /** Has there been one since now? */
    fun watch(): () -> Boolean { val at = count.get(); return { count.get() != at } }
}

/** Speaker separation of stored transcripts on this phone: [PostDiarizer] with the real recordings, models and works. */
class Separation(private val g: AppGraph) {
    private val context get() = g.appContext
    private val json = Json { ignoreUnknownKeys = true }
    private val sql = RoomBackupSql(g.db)
    private val spool = PcmSpool(File(context.cacheDir, "stt-pcm"))

    val jobs = DiarizeJobs(sql)

    val summaries = SummaryStart(jobs, RoomTx(g.db), object : SummaryStart.Env {
        override suspend fun bridgeReady() = g.settings.current().bridgeConfigured
        override suspend fun state(id: Long): RecordingState? = g.recordings.get(id)?.takeIf { it.deletedAtMs == null }?.state
        override suspend fun setPending(id: Long, reason: String) { g.recordings.transition(id, RecordingState.SUMMARY_PENDING, reason) }
        override suspend fun createExtras(id: Long) = createAutoExtras(id)
        override fun enqueue(id: Long, manual: Boolean) = WorkScheduler.enqueueSummarize(context, id, manual)
        override fun enqueuePending() = WorkScheduler.enqueueSummarizePending(context)
        override suspend fun notifyNoBridge(id: Long) {
            g.recordings.get(id)?.let { Notifications.transcribedWaitingSummary(context, id, it.displayName, SummaryStart.NO_BRIDGE) }
        }
    })

    private inner class Phone(private val worker: CoroutineWorker?) : PostDiarizer.Env {
        override suspend fun settings() = g.settings.current().let {
            PostDiarizer.Settings(it.postDiarize && g.sttModels.canDiarize, it.diarizeChargeOnlyLong, it.restoreInProgress)
        }

        override suspend fun source(id: Long): PostDiarizer.Source? = withContext(Dispatchers.IO) {
            val r = g.recordings.get(id)?.takeIf { it.deletedAtMs == null } ?: return@withContext null
            PostDiarizer.Source(r.title ?: r.displayName, r.durationMs, transcriptOf(r), DiarizeApply.hasUserSpeakers(sql, id), hasAudio(r))
        }

        override fun open(): PostDiarizer.Separator? {
            val m = OnDeviceDiarizer.from(g.sttModels)?.takeIf { g.sttModels.isDiarizeReady() } ?: return null
            g.sttModels.beginSeparation()
            return object : PostDiarizer.Separator {
                override fun process(audio: FloatArray, people: Int) = m.process(audio, if (people > 0) people else speakers, DiarizationRules.DEFAULT_THREADS)
                override fun close() = g.sttModels.endSeparation()
            }
        }

        var speakers = 0
        private val restored = pauses.watch()

        override fun power() = PostDiarizer.Power(BatteryState.isCharging(context), BatteryState.percent(context))
        override fun heap() = Runtime.getRuntime().let { PostDiarizer.Heap(it.maxMemory(), it.totalMemory() - it.freeMemory()) }

        override fun collect() = Runtime.getRuntime().gc()

        override suspend fun decode(id: Long, mediaCodecOnly: Boolean, out: PcmSpool.Writer) = withContext(Dispatchers.IO) {
            val uri = g.recordings.get(id)?.mediaUri ?: throw java.io.FileNotFoundException()
            AudioStreamDecoder(context).decode(uri, CHUNK, mediaCodecOnly) { out.write(it) }
        }

        override fun stopCause(): PostDiarizer.Stop = when {
            worker?.stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT -> PostDiarizer.Stop.TIME_LIMIT
            worker?.stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP -> if (restored()) PostDiarizer.Stop.RESTORE else PostDiarizer.Stop.CANCELLED
            else -> PostDiarizer.Stop.SYSTEM
        }

        override suspend fun identify(id: Long) = nameVoices(id)
        override suspend fun releaseSummary(id: Long) { summaries.releaseSummary(id) }
        override suspend fun waiting(id: Long, state: DiarizeState) {
            if (state == DiarizeState.WAIT_CHARGE) WorkScheduler.scheduleSeparateOnCharging(context)
            // The download may have ended between the check and this wait.
            if (state == DiarizeState.WAIT_MODEL) modelsInstalled()
        }
        override suspend fun again(id: Long) = WorkScheduler.enqueueSeparate(context, id)
        override suspend fun done(id: Long, name: String, speakers: Int) {
            if (g.recordings.get(id)?.let { it.deletedAtMs == null } == true) Notifications.speakersFound(context, id, name, speakers)
            WorkScheduler.resendToPc(context, id)
        }
    }

    /** The same people in the pieces a recording was sent in ([PieceVoices]). */
    internal val pieceVoices = PieceVoices(File(context.cacheDir, PieceVoices.DIR), object : PieceVoices.Env {
        override suspend fun open(): PieceVoices.Voices? {
            val model = VoiceModels.campplusZhCnCommon
            if (g.settings.current().restoreInProgress || !g.voiceModels.isReady(model)) return null
            g.sttModels.beginSeparation()
            val embedder = try { VoiceEmbedder.open(g.voiceModels.modelFile(model).toPath()) } catch (e: Throwable) { g.sttModels.endSeparation(); throw e }
            return object : PieceVoices.Voices {
                override fun embed(samples: FloatArray) = embedder.embedSamples(samples)
                override fun close() = try { embedder.close() } finally { g.sttModels.endSeparation() }
            }
        }

        override suspend fun decode(id: Long, out: PcmSpool.Writer): Boolean {
            val uri = g.recordings.get(id)?.mediaUri ?: return false
            return ErrorReporter.during(ReportStage.AUDIO_DECODE) { AudioStreamDecoder(context).decodeFast(uri, CHUNK) { out.write(it) } }
        }

        override suspend fun people() = g.settings.current().diarizeSpeakers
        override suspend fun released() = resumeQueue()
        override fun usableSpace() = context.cacheDir.usableSpace
    })

    private val pauses = RestorePauses()

    private fun diarizer(phone: Phone) = PostDiarizer(jobs, DiarizeApply(sql, jobs, g.guesses), spool, phone)

    fun transcriptOf(r: RecordingEntity): Transcript? = r.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }

    private fun hasAudio(r: RecordingEntity): Boolean = !RestoredAudio.isPlaceholder(r) &&
        runCatching { context.contentResolver.openFileDescriptor(Uri.parse(r.mediaUri), "r")?.use { true } }.getOrNull() == true

    // ---- after a transcription

    /**
     * Stores the job of a transcript that has just been saved, inside the same transaction. The engine's speakers are kept as
     * they are; only a transcript without any gets a job.
     */
    fun planInTx(id: Long, t: Transcript, on: Boolean) {
        if (on && PostDiarizer.eligible(t)) jobs.put(id, TranscriptKey.of(t), DiarizeState.QUEUED) else jobs.remove(id)
    }

    suspend fun automatic(): Boolean = Phone(null).settings().on

    /** Names for the voices, when the transcript has speakers. Never fails, at most 30 s. */
    suspend fun nameVoices(id: Long) {
        try {
            withTimeoutOrNull(30_000L) { g.voiceIdentifier.run(id) } ?: VoiceDiag.note(VoiceFail.TIMEOUT)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VoiceDiag.note(VoiceFail.DB, e)
        }
    }

    // ---- running

    /** Works through the queue inside [worker]. [show] puts the notification up in the worker's own service. */
    suspend fun drain(worker: CoroutineWorker, show: suspend (title: String, name: String) -> Boolean) {
        try {
            val phone = Phone(worker)
            phone.speakers = g.settings.current().diarizeSpeakers.coerceIn(0, 6)
            diarizer(phone).drain { name, ms ->
                show("기기에서 화자 분리 중 · 약 ${DiarizationRules.separateMinutes(ms)}분", name) && confirmForeground()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReporter.report(ReportDomain.DIARIZE, ReportCode.FAILED, throwable = e)
            android.util.Log.w("KirokSeparate", "queue stopped: ${e.javaClass.simpleName}")
        }
    }

    /**
     * WorkManager reports success before the system has accepted the service, and a refused start is only logged there.
     * So the process itself is asked whether it is in the foreground.
     */
    private suspend fun confirmForeground(): Boolean {
        repeat(15) {
            if (inForeground()) return true
            delay(200)
        }
        return false
    }

    fun inForeground(): Boolean = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
        .importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE

    // ---- triggers

    /** "화자 분리 실행". Null: started or already running; otherwise why not. */
    suspend fun request(id: Long): String? = withContext(Dispatchers.IO) {
        val r = g.recordings.get(id)?.takeIf { it.deletedAtMs == null } ?: return@withContext null
        val t = transcriptOf(r)?.takeIf(PostDiarizer::eligible) ?: return@withContext null
        if (!hasAudio(r)) return@withContext io.github.stopthinkingman.kirok.data.diarize.DiarizeReason.NO_AUDIO.text
        if (jobs.request(id, TranscriptKey.of(t))) WorkScheduler.enqueueSeparate(context, id)
        null
    }

    /** What of the user's keeps this recording from being separated again. */
    suspend fun userWork(id: Long): SeparationRules.UserWork? = withContext(Dispatchers.IO) {
        when {
            DiarizeApply.assignedByUser(sql, id) -> SeparationRules.UserWork.ASSIGNED
            DiarizeApply.namedByUser(sql, id) -> SeparationRules.UserWork.NAMED
            else -> null
        }
    }

    /** A new speaker for an utterance: a number nothing is stored under yet. */
    suspend fun newSpeaker(id: Long, shown: Collection<String>): String = withContext(Dispatchers.IO) {
        SpeakerIds.next(shown + DiarizeApply.usedLabels(sql, id, g.recordings.get(id)?.let(::transcriptOf)))
    }

    suspend fun foundByVoice(id: Long): Set<String> = withContext(Dispatchers.IO) { DiarizeApply.foundByVoice(sql, id) }

    /** "다시 나누기" into [people]: the same queue and conditions. Null: started; otherwise why not. */
    suspend fun requestAgain(id: Long, people: Int): String? = withContext(Dispatchers.IO) {
        val r = g.recordings.get(id)?.takeIf { it.deletedAtMs == null } ?: return@withContext null
        val t = transcriptOf(r)?.takeIf(PostDiarizer::again) ?: return@withContext null
        if (DiarizeApply.hasUserSpeakers(sql, id)) return@withContext io.github.stopthinkingman.kirok.data.diarize.DiarizeReason.HAS_NAMES.text
        if (!hasAudio(r)) return@withContext io.github.stopthinkingman.kirok.data.diarize.DiarizeReason.NO_AUDIO.text
        if (jobs.requestAgain(id, TranscriptKey.of(t), people)) WorkScheduler.enqueueSeparate(context, id)
        null
    }

    private fun start(ids: List<Long>) = ids.forEach { WorkScheduler.enqueueSeparate(context, it) }

    suspend fun modelsInstalled() = withContext(Dispatchers.IO) {
        if (g.sttModels.isDiarizeReady() && OnDeviceDiarizer.from(g.sttModels) != null) start(jobs.wake(DiarizeState.WAIT_MODEL))
    }

    suspend fun charging() = withContext(Dispatchers.IO) { start(jobs.wake(DiarizeState.WAIT_CHARGE)) }

    /** The app is on screen: a service may start now, and the battery may have changed. */
    suspend fun appOpened() = withContext(Dispatchers.IO) {
        jobs.wake(DiarizeState.WAIT_FOREGROUND, DiarizeState.WAIT_CHARGE)
        if (g.settings.current().restoreInProgress) return@withContext
        start(jobs.queued())
    }

    /** The switch changed: jobs waiting for something decide again. */
    suspend fun settingChanged() = appOpened()

    /** Before the works are cancelled, so a stopped run knows it was us. */
    fun pauseForRestore() = pauses.pause()

    /** Every 15 minutes: queued jobs whose worker is gone, however that happened. One worker takes them all. */
    suspend fun resumeQueue() = withContext(Dispatchers.IO) {
        if (!DiarizeStep.HEAVY.isLocked) jobs.nextQueued()?.let { WorkScheduler.enqueueSeparate(context, it) }
    }

    /** Process start, and the end of a restore: rows, files and summaries a dead process left. */
    suspend fun repair() = withContext(Dispatchers.IO) {
        jobs.repair()
        spool.sweepPost(jobs::isRunning)
        pieceVoices.sweep()
        modelsInstalled()
        start(jobs.queued())
        summaries.repair()
    }

    private suspend fun createAutoExtras(id: Long) {
        val rec = g.recordings.get(id) ?: return
        // Re-transcription of a recording that already has summaries is not a "new" recording: no back-fill.
        if (g.db.summaries().listFor(id).isNotEmpty()) return
        val s = g.settings.current()
        val source = rec.sourceId?.let { g.db.watchSources().get(it) }
        val templates = g.db.summaryTemplates().active().associateBy { it.id }
        val rule = io.github.stopthinkingman.kirok.data.summaries.AutoRules.ruleFor(source, io.github.stopthinkingman.kirok.data.summaries.AutoRules.decode(s.globalAutoRule))
        val primary = io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner.resolve(rec, source, s) { templates[it] }
        io.github.stopthinkingman.kirok.data.summaries.AutoRules.extras(rule, primary.key, System.currentTimeMillis(), s.bridgeCapabilities) { templates[it] }
            .forEach { g.summaries.requestExtra(id, it) }
    }

    private companion object { const val CHUNK = 1600 }
}
