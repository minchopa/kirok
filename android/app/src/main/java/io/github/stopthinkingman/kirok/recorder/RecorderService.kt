package io.github.stopthinkingman.kirok.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import io.github.stopthinkingman.kirok.KirokApp
import io.github.stopthinkingman.kirok.MainActivity
import io.github.stopthinkingman.kirok.R
import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.db.RecorderSessionEntity
import io.github.stopthinkingman.kirok.graph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * §5.2 in-app recording: microphone foreground service, started only from a visible activity.
 * AudioRecord (48 kHz mono PCM16) → MediaCodec AAC-LC 64 kbps → ADTS appended to `filesDir/recorder/<id>.aac.part`
 * (flushed + fsync'd every 2 s). Pause = PCM is read but not encoded, so positions = encoded samples (§5.3).
 */
class RecorderService : Service() {
    enum class Status { IDLE, STARTING, RECORDING, PAUSED, SAVING }

    data class Ui(
        val status: Status = Status.IDLE,
        val sessionId: Long? = null,
        val positionMs: Long = 0,
        val level: Float = 0f,
        val pausedReason: String? = null,
        val message: String? = null,
        val lastRecordingId: Long? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val policy = InterruptionPolicy()
    private var thread: Thread? = null
    private var startJob: Job? = null
    private var callbacksRegistered = false
    @Volatile private var stopRequested = false
    @Volatile private var audioSessionId = 0
    @Volatile private var wake: WakeKeeper? = null
    private val main = Handler(Looper.getMainLooper())
    private lateinit var audio: AudioManager
    private var session: RecorderSessionEntity? = null

    private val modeListener = AudioManager.OnModeChangedListener { mode -> onPolicy { policy.onMode(mode, now()) } }
    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            val mine = configs.firstOrNull { it.clientAudioSessionId == audioSessionId } ?: return
            onPolicy { policy.onSilenced(mine.isClientSilenced, now()) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(AudioManager::class.java)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH_RECORDING, "현장 녹음", NotificationManager.IMPORTANCE_LOW).apply {
                description = "녹음 중에 항상 표시됩니다"; setSound(null, null); enableVibration(false); setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent.getStringExtra(EXTRA_TITLE))
            ACTION_PAUSE -> userPause()
            ACTION_RESUME -> userResume()
            ACTION_MARK -> mark(null, MomentEntity.ORIGIN_LIVE)
            ACTION_STOP -> stop()
        }
        return START_NOT_STICKY
    }

    // ---- lifecycle

    @SuppressLint("MissingPermission")
    private fun start(title: String?) {
        if (running) return
        // Recording and playback never overlap: pause whatever recording is playing.
        runCatching { graph.playback.pause() }
        // Must call startForeground promptly after startForegroundService, even if we bail out right after.
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(Ui(Status.RECORDING)), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            _state.value = Ui(message = "녹음을 시작할 수 없어요 (${e.javaClass.simpleName})"); stopSelf(); return
        }
        val problem = when {
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> "마이크 권한이 필요해요"
            !InterruptionPolicy.canStart(audio.mode) -> CALL_BLOCK_MESSAGE
            !RecorderStorage.canStart(filesDir.usableSpace) -> "저장 공간이 200MB 미만이라 녹음을 시작할 수 없어요"
            else -> null
        }
        if (problem != null) { _state.value = Ui(message = problem); shutdown(); return }

        running = true
        stopRequested = false
        recordError = null
        feeder = PcmFeeder(SystemClock::elapsedRealtime)
        _state.value = Ui(Status.STARTING)
        startJob = scope.launch {
            val s = try {
                createSession(title)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main.immediate) {
                    _state.update { it.copy(message = "녹음을 시작하지 못했어요 (${e.javaClass.simpleName})") }
                    if (!stopRequested) shutdown()
                }
                return@launch
            }
            withContext(Dispatchers.Main.immediate) {
                session = s
                currentSessionId = s.id
                if (stopRequested || !running) return@withContext
                policy.onMode(audio.mode, now())
                audio.addOnModeChangedListener(mainExecutor, modeListener)
                audio.registerAudioRecordingCallback(recordingCallback, main)
                callbacksRegistered = true
                val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kirok:recorder")
                    .apply { setReferenceCounted(false) }
                wake = WakeKeeper({ lock.acquire(it) }, { if (lock.isHeld) runCatching { lock.release() } }, SystemClock::elapsedRealtime)
                    .also { it.start() }
                val paused = synchronized(policy) { policy.paused }
                _state.value = Ui(if (paused) Status.PAUSED else Status.RECORDING, sessionId = s.id)
                updateNotification()
                val t = Thread({ loop(File(s.partPath)) }, "recorder")
                thread = t
                t.start()
            }
        }
    }

    private suspend fun createSession(title: String?): RecorderSessionEntity {
        val dir = File(filesDir, "recorder").apply { mkdirs() }
        val dao = graph.db.recorderSessions()
        val now = System.currentTimeMillis()
        val id = dao.insert(RecorderSessionEntity(state = RecorderSessionEntity.STATE_RECORDING, partPath = "", startedAtMs = now, title = title))
        if (id <= 0) error("recorder session insert failed")
        return RecorderSessionEntity(id = id, state = RecorderSessionEntity.STATE_RECORDING, partPath = File(dir, "$id.aac.part").path, startedAtMs = now, title = title)
            .also { dao.update(it) }
    }

    private fun stop() {
        if (!running || stopRequested) return
        stopRequested = true
        _state.update { it.copy(status = Status.SAVING) }
        updateNotification()
        scope.launch {
            val outcome = RecorderStopFlow.run(
                awaitStart = { startJob?.join() },
                joinWorker = {
                    val t = thread
                    if (t == null) true else {
                        runCatching { t.join(10_000) }
                        !t.isAlive
                    }
                },
                hasSession = { session != null },
                finalize = finalize@{
                    val s = session ?: return@finalize RecorderStopFlow.Finalize.Failed
                    noteGaps(s.id)
                    RecorderRecovery.lock.withLock {
                        val latest = try {
                            graph.db.recorderSessions().get(s.id) ?: s
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            s
                        }
                        try {
                            RecorderStopFlow.Finalize.Saved(M4aFinalizer(this@RecorderService).finalize(latest, recovered = false).recordingId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            RecorderStopFlow.Finalize.Failed
                        }
                    }
                },
            )
            session?.id?.let { id ->
                if (!RecorderStopFlow.unsaved(outcome)) return@let
                if (outcome.message == RecorderStopFlow.STOP_TIMED_OUT) thread?.let { RecorderRecovery.stillWriting(id, it) }
                // In the app's scope: this service ends right away.
                val app = applicationContext
                (application as KirokApp).appScope.launch { runCatching { RecorderRecovery.retry(app, id) } }
            }
            withContext(Dispatchers.Main.immediate) {
                _state.value = Ui(lastRecordingId = outcome.recordingId, message = outcome.message ?: recordError)
                shutdown()
            }
        }
    }

    private fun releaseResources() {
        if (callbacksRegistered) {
            runCatching { audio.removeOnModeChangedListener(modeListener) }
            runCatching { audio.unregisterAudioRecordingCallback(recordingCallback) }
            callbacksRegistered = false
        }
        wake?.stop()
        wake = null
        audioSessionId = 0
    }

    private fun shutdown() {
        releaseResources()
        running = false
        currentSessionId = null
        session = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopRequested = true
        startJob?.cancel()
        releaseResources()
        running = false
        currentSessionId = null
        session = null
        scope.cancel()
        super.onDestroy()
    }

    // ---- user actions

    private fun userPause() {
        if (stopRequested) return
        synchronized(policy) { policy.userPause(now()) }
        publishPause(null)
        persistState(RecorderSessionEntity.STATE_PAUSED)
    }

    private fun userResume() {
        if (stopRequested) return
        val ok = synchronized(policy) { policy.userResume(now()) }
        if (!ok) { _state.update { it.copy(message = CALL_RESUME_MESSAGE) }; return }
        runCatching { graph.playback.pause() }
        _state.update { it.copy(status = Status.RECORDING, pausedReason = null, message = null) }
        persistState(RecorderSessionEntity.STATE_RECORDING)
        updateNotification()
    }

    private fun mark(text: String?, origin: String) {
        val id = session?.id ?: return
        val t = _state.value.positionMs
        scope.launch { runCatching { graph.moments.mark(null, id, t, text, origin) } }
    }

    /** Sound the encoder could not take is missing from the file: said in a mark where the first gap is. */
    private suspend fun noteGaps(sessionId: Long) {
        val dropped = feeder.droppedSamples
        if (dropped == 0L) return
        android.util.Log.w("KirokRecorder", "session $sessionId: dropped $dropped samples")
        val seconds = String.format(java.util.Locale.KOREA, "%.1f", dropped.toDouble() / Adts.SAMPLE_RATE)
        runCatching { graph.moments.mark(null, sessionId, RecorderClock.ms(feeder.firstGapAt), "녹음이 밀려 소리 약 ${seconds}초가 빠졌어요", MomentEntity.ORIGIN_AUTO) }
    }

    // ---- interruption policy (§5.6)

    private fun onPolicy(block: () -> InterruptionPolicy.Action?) {
        val action = synchronized(policy) { block() } ?: return
        handle(action)
    }

    private fun handle(action: InterruptionPolicy.Action) {
        // It is being saved: a call now changes nothing any more.
        if (stopRequested) return
        when (action) {
            is InterruptionPolicy.Action.AutoPause -> {
                mark(action.label, MomentEntity.ORIGIN_AUTO)
                publishPause(action.label)
                persistState(RecorderSessionEntity.STATE_PAUSED)
                alert(action.label)
            }
            is InterruptionPolicy.Action.AutoResume -> {
                runCatching { graph.playback.pause() }
                mark(action.label, MomentEntity.ORIGIN_AUTO)
                _state.update { it.copy(status = Status.RECORDING, pausedReason = null) }
                persistState(RecorderSessionEntity.STATE_RECORDING)
                updateNotification()
                alert("녹음을 다시 시작했어요")
            }
            InterruptionPolicy.Action.RemindPaused -> alert("녹음이 일시정지 상태예요")
        }
    }

    private fun publishPause(reason: String?) {
        _state.update { it.copy(status = Status.PAUSED, pausedReason = reason) }
        updateNotification()
    }

    private fun persistState(state: String) {
        val id = session?.id ?: return
        val samples = feeder.encodedSamples
        scope.launch {
            // Only for a recovery: the recording goes on without it. The lock keeps it from writing over what the finalizer wrote.
            runCatching {
                RecorderRecovery.lock.withLock {
                    val dao = graph.db.recorderSessions()
                    if (!stopRequested) dao.get(id)?.let { dao.update(it.copy(state = state, sampleCount = samples, updatedAtMs = System.currentTimeMillis())) }
                }
            }
        }
    }

    // ---- audio loop (dedicated thread)

    @Volatile private var feeder = PcmFeeder(SystemClock::elapsedRealtime)

    /** Why the audio loop ended early; shown after the part recorded so far is saved. Main thread only. */
    private var recordError: String? = null

    @SuppressLint("MissingPermission")
    private fun loop(part: File) {
        val rate = Adts.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var rec: AudioRecord? = null
        var codec: MediaCodec? = null
        var out: FileOutputStream? = null
        try {
            val output = FileOutputStream(part, true)
            out = output
            rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, PcmFeeder.MIC_BUFFER_BYTES))
            audioSessionId = rec.audioSessionId
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, Adts.CHANNELS).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, Adts.BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply { configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start() }
            rec.startRecording()
            val pcm = ByteArray(4096)
            val info = MediaCodec.BufferInfo()
            val encoder = input(codec, info, output)
            var lastFlush = SystemClock.elapsedRealtime()
            var lastStorage = lastFlush
            var lastUi = 0L
            val readErrors = ReadErrorLimit()
            while (!stopRequested) {
                val n = rec.read(pcm, 0, pcm.size)
                if (readErrors.failed(n)) error("AudioRecord.read=$n")
                if (n <= 0) { if (n < 0) SystemClock.sleep(20); continue }
                val paused = synchronized(policy) { policy.paused }
                if (!paused) feeder.feed(encoder, pcm, n)
                drain(codec, info, output, false)
                val t = SystemClock.elapsedRealtime()
                if (t - lastUi >= 100) {
                    lastUi = t
                    _state.update { it.copy(positionMs = RecorderClock.ms(feeder.encodedSamples), level = if (paused) 0f else peak(pcm, n)) }
                }
                synchronized(policy) { policy.tick(now()) }?.let { a -> main.post { handle(a) } }
                if (t - lastFlush >= 2_000) {
                    lastFlush = t
                    wake?.keep()
                    output.flush(); runCatching { output.fd.sync() }
                    persistState(if (paused) RecorderSessionEntity.STATE_PAUSED else RecorderSessionEntity.STATE_RECORDING)
                }
                if (t - lastStorage >= 30_000) {
                    lastStorage = t
                    if (RecorderStorage.mustStop(filesDir.usableSpace, part.length())) {
                        main.post { alert("저장 공간이 부족해 녹음을 끝내고 저장하고 있어요"); stop() }
                    }
                }
            }
            feeder.end(encoder)
            drain(codec, info, output, true)
        } catch (e: Exception) {
            main.post {
                recordError = "녹음 중 오류가 나서 여기까지만 저장했어요 (${e.javaClass.simpleName})"
                alert("녹음 중 오류가 나서 녹음을 끝냈어요")
                stop()
            }
        } finally {
            runCatching { out?.flush(); out?.fd?.sync() }
            runCatching { out?.close() }
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    private fun input(codec: MediaCodec, info: MediaCodec.BufferInfo, out: FileOutputStream) = object : PcmFeeder.Encoder {
        override fun offer(pcm: ByteArray, off: Int, len: Int, ptsUs: Long): Int {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx < 0) return 0
            val buf = codec.getInputBuffer(idx)!!
            buf.clear()
            val taken = minOf(len, buf.capacity())
            buf.put(pcm, off, taken)
            codec.queueInputBuffer(idx, 0, taken, ptsUs, 0)
            return taken
        }

        override fun offerEnd(ptsUs: Long): Boolean {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            return idx >= 0
        }

        override fun drain() = drain(codec, info, out, false)
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, out: FileOutputStream, eos: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + if (eos) 3_000 else 0
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, if (eos) 10_000 else 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) { if (eos && SystemClock.elapsedRealtime() < deadline) continue else return }
            if (idx < 0) continue // format / buffers changed
            val buf = codec.getOutputBuffer(idx)!!
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val bytes = ByteArray(info.size)
                buf.position(info.offset); buf.get(bytes)
                Adts.write(out, bytes)
            }
            codec.releaseOutputBuffer(idx, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        }
    }

    private fun peak(pcm: ByteArray, n: Int): Float {
        var max = 0
        var i = 0
        while (i + 1 < n) { val v = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8); max = maxOf(max, kotlin.math.abs(v.toShort().toInt())); i += 2 }
        return (max / 32768f).coerceIn(0f, 1f)
    }

    // ---- notifications

    private fun notification(ui: Ui): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).putExtra(EXTRA_OPEN_RECORDER, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fun action(a: String, req: Int) = PendingIntent.getService(
            this, req, Intent(this, RecorderService::class.java).setAction(a), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val paused = ui.status == Status.PAUSED
        // Lock screen: only "녹음 중"/"일시정지" and the time — never the title or memo text.
        return NotificationCompat.Builder(this, CH_RECORDING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(when (ui.status) {
                Status.SAVING -> "녹음 저장 중"; Status.STARTING -> "녹음 준비 중"; Status.PAUSED -> "녹음 일시정지"; else -> "녹음 중"
            })
            .setContentText(ui.pausedReason ?: if (paused) "재개를 누르면 이어서 녹음합니다" else "앱에서 표시·메모·사진을 남길 수 있어요")
            .setOngoing(true).setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .setUsesChronometer(ui.status == Status.RECORDING)
            .setWhen(System.currentTimeMillis() - ui.positionMs)
            .apply {
                if (ui.status != Status.SAVING && ui.status != Status.STARTING) {
                    addAction(0, "⚑ 표시", action(ACTION_MARK, 1))
                    if (paused) addAction(0, "재개", action(ACTION_RESUME, 2)) else addAction(0, "일시정지", action(ACTION_PAUSE, 3))
                    addAction(0, "종료", action(ACTION_STOP, 4))
                }
            }
            .build()
    }

    private fun updateNotification() {
        if (!running) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(_state.value))
    }

    private fun alert(text: String) {
        val n = NotificationCompat.Builder(this, io.github.stopthinkingman.kirok.worker.Notifications.CH_ACTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(text)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        runCatching { getSystemService(NotificationManager::class.java).notify(ALERT_ID, n) }
    }

    private fun now() = SystemClock.elapsedRealtime()

    companion object {
        const val CH_RECORDING = "recording"
        const val NOTIFICATION_ID = 2001
        const val ALERT_ID = 2002
        const val ACTION_START = "io.github.stopthinkingman.kirok.recorder.START"
        const val ACTION_PAUSE = "io.github.stopthinkingman.kirok.recorder.PAUSE"
        const val ACTION_RESUME = "io.github.stopthinkingman.kirok.recorder.RESUME"
        const val ACTION_MARK = "io.github.stopthinkingman.kirok.recorder.MARK"
        const val ACTION_STOP = "io.github.stopthinkingman.kirok.recorder.STOP"
        const val EXTRA_TITLE = "title"
        const val EXTRA_OPEN_RECORDER = "open_recorder"
        const val CALL_BLOCK_MESSAGE = "통화 중에는 녹음할 수 없어요. 통화 녹음은 전화 앱의 기본 통화 녹음을 켜 두면 자동으로 정리됩니다"
        const val CALL_RESUME_MESSAGE = "통화가 끝나면 다시 시작할 수 있어요"

        @Volatile var running = false; private set
        @Volatile var currentSessionId: Long? = null; private set
        private val _state = MutableStateFlow(Ui())
        val state: StateFlow<Ui> get() = _state

        /** Only from a visible activity (while-in-use microphone FGS rule, §5.2). */
        fun start(context: Context, title: String? = null) {
            context.startForegroundService(Intent(context, RecorderService::class.java).setAction(ACTION_START).putExtra(EXTRA_TITLE, title))
        }

        fun send(context: Context, action: String) {
            if (!running) return
            context.startService(Intent(context, RecorderService::class.java).setAction(action))
        }

        fun clearMessage() { _state.update { it.copy(message = null) } }
        fun consumeLastRecording() { _state.update { it.copy(lastRecordingId = null) } }
    }
}

/**
 * Pure stop/finalize ordering: wait for startup, never run the finalizer concurrently with a still-writing
 * recording thread, and turn the outcome into the existing user-facing messages.
 */
internal object RecorderStopFlow {
    sealed interface Finalize {
        data class Saved(val recordingId: Long?) : Finalize
        data object Failed : Finalize
    }

    data class Outcome(val recordingId: Long?, val message: String?)

    const val SAVE_FAILED = "녹음을 저장하지 못했어요. 다음에 앱을 열 때 복구를 시도합니다"
    const val STOP_TIMED_OUT = "녹음 파일을 마무리하지 못했어요. 다음에 앱을 열 때 복구를 시도합니다"
    const val NOTHING_RECORDED = "녹음된 내용이 없어 저장하지 않았어요"

    fun unsaved(outcome: Outcome) = outcome.message == SAVE_FAILED || outcome.message == STOP_TIMED_OUT

    suspend fun run(
        awaitStart: suspend () -> Unit,
        joinWorker: suspend () -> Boolean,
        hasSession: () -> Boolean,
        finalize: suspend () -> Finalize,
    ): Outcome {
        awaitStart()
        if (!joinWorker()) return Outcome(null, STOP_TIMED_OUT)
        if (!hasSession()) return Outcome(null, SAVE_FAILED)
        return when (val r = finalize()) {
            is Finalize.Saved -> Outcome(r.recordingId, if (r.recordingId == null) NOTHING_RECORDED else null)
            Finalize.Failed -> Outcome(null, SAVE_FAILED)
        }
    }
}
