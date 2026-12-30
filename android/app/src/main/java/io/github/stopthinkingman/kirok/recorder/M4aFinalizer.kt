package io.github.stopthinkingman.kirok.recorder

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import io.github.stopthinkingman.kirok.data.db.RecorderSessionEntity
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.util.Hashing
import io.github.stopthinkingman.kirok.util.MediaUris
import io.github.stopthinkingman.kirok.worker.SilenceCheck
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * §5.3/§5.4 — ADTS `.part` → M4A (no re-encode) → `Recordings/Kirok/` via MediaStore, in the order
 * that keeps the watcher from importing it a second time:
 *  1. MediaStore item with IS_PENDING=1 (URI remembered in the session)
 *  2. M4A written there, SHA-256 computed
 *  3. `recordings` row inserted with `MediaUris.canonical(uri)` (explicit, autoEligible=false)
 *  4. IS_PENDING=0
 *  5. temp files deleted, moments moved from the session to the recording
 * Every step is idempotent so recovery after a crash can simply run it again.
 */
class M4aFinalizer(private val context: Context) {
    private val g get() = context.graph
    private val resolver = context.contentResolver

    data class Result(val recordingId: Long?, val durationMs: Long)

    suspend fun finalize(session: RecorderSessionEntity, recovered: Boolean): Result = withContext(Dispatchers.IO) {
        val dao = g.db.recorderSessions()
        var s = session.copy(state = RecorderSessionEntity.STATE_FINALIZING, updatedAtMs = System.currentTimeMillis())
        dao.update(s)
        val part = File(s.partPath)
        val m4a = File(part.parentFile, "${s.id}.m4a")
        val started = Date(s.startedAtMs)
        val name = "녹음 " + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(started) + ".m4a"

        val steps = object : FinalizeFlow.Steps {
            override val pendingUri get() = s.pendingUri
            override suspend fun existingRow(uri: String) = g.recordings.findByUri(MediaUris.canonical(uri))?.let {
                FinalizeFlow.Existing(it.id, it.durationMs, it.state == RecordingState.DETECTED)
            }
            override fun partExists() = part.exists()
            override fun mux() = mux(part, m4a)
            override fun deletePending(uri: String) { runCatching { resolver.delete(Uri.parse(uri), null, null) } }
            override suspend fun createPending(): String {
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, RELATIVE_PATH)
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                    put(MediaStore.Audio.Media.DATE_TAKEN, s.startedAtMs)
                }
                val created = resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                    ?: error("MediaStore insert failed")
                s = s.copy(pendingUri = created.toString(), updatedAtMs = System.currentTimeMillis())
                dao.update(s)
                return created.toString()
            }
            override fun writeAndHash(uri: String): String {
                (resolver.openOutputStream(Uri.parse(uri), "wt") ?: error("cannot open $uri")).use { out ->
                    m4a.inputStream().use { it.copyTo(out, 256 * 1024) }
                }
                return m4a.inputStream().use { Hashing.sha256Hex(it) }
            }
            override suspend fun insertRow(uri: String, sha: String, durationMs: Long): Long {
                val key = MediaUris.canonical(uri)
                g.recordings.findByUri(key)?.let { return it.id }
                val id = g.recordings.insert(
                    RecordingEntity(
                        mediaUri = key,
                        autoEligible = false,
                        displayName = name,
                        mimeType = "audio/mp4",
                        source = RecordingSource.RECORDED,
                        sizeBytes = m4a.length(),
                        durationMs = durationMs,
                        dateAddedSec = System.currentTimeMillis() / 1000,
                        recordedAtMs = s.startedAtMs,
                        audioSha256 = sha,
                        title = s.title ?: if (recovered) "복구된 녹음" else null,
                        relativePath = RELATIVE_PATH,
                        state = RecordingState.DETECTED,
                    ),
                )
                return id.takeIf { it > 0 } ?: g.recordings.findByUri(key)?.id ?: error("recording row was not stored")
            }
            override fun publish(uri: String): Int =
                resolver.update(Uri.parse(uri), ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            override suspend fun queueOrSkip(id: Long, durationMs: Long) {
                val st = g.settings.current()
                val tooShort = durationMs < st.minDurationSec * 1000L
                val wanted = st.recordAutoProcess && !recovered && !tooShort
                val silent = wanted && durationMs < SilenceCheck.BELOW_MS &&
                    g.recordings.get(id)?.let { SilenceCheck.silent(context, it.mediaUri, durationMs) } == true
                if (wanted && !silent) {
                    g.recordings.transition(id, RecordingState.QUEUED, "현장 녹음")
                    WorkScheduler.enqueueTranscribe(context)
                } else {
                    g.recordings.transition(
                        id, RecordingState.SKIPPED,
                        when {
                            recovered -> "복구된 녹음 · 눌러서 처리"
                            tooShort -> "${st.minDurationSec}초 미만 녹음이라 자동 처리하지 않았어요 · 눌러서 처리"
                            silent -> SilenceCheck.REASON + " · 눌러서 처리"
                            else -> "녹음 후 처리 대기 · 눌러서 처리"
                        },
                    )
                }
            }
            override suspend fun finish(recordingId: Long?, durationMs: Long) = finish(s, recordingId, part, m4a)
            override suspend fun keep() {
                // The .part file and the FINALIZING session stay: RecorderRecovery runs the steps again later.
                m4a.delete()
                dao.update(s.copy(state = RecorderSessionEntity.STATE_FINALIZING, updatedAtMs = System.currentTimeMillis()))
            }
        }
        val out = FinalizeFlow.run(steps)
        Result(out.recordingId, out.durationMs)
    }

    private suspend fun finish(s: RecorderSessionEntity, recordingId: Long?, part: File, m4a: File) {
        if (recordingId != null) runCatching { g.moments.moveSession(s.id, recordingId) }
        else runCatching { g.db.moments().listSession(s.id).forEach { g.moments.delete(it.id) } }
        g.db.recorderSessions().update(
            s.copy(state = RecorderSessionEntity.STATE_DONE, resultRecordingId = recordingId, pendingCaptureJson = null, updatedAtMs = System.currentTimeMillis()),
        )
        part.delete(); m4a.delete()
    }

    /** Re-wraps ADTS frames into MP4 (AAC passthrough). Returns the number of frames written. */
    private fun mux(part: File, out: File): Long {
        out.delete()
        var frames = 0L
        var muxer: MediaMuxer? = null
        var track = -1
        try {
            part.inputStream().use { input ->
                val reader = Adts.Reader(input)
                val info = MediaCodec.BufferInfo()
                var buf = ByteBuffer.allocate(8192)
                while (true) {
                    val f = reader.next() ?: break
                    if (muxer == null) {
                        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, f.sampleRate, f.channels.coerceAtLeast(1))
                        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(Adts.audioSpecificConfig(f.sampleRate, f.channels.coerceAtLeast(1))))
                        fmt.setInteger(MediaFormat.KEY_BIT_RATE, Adts.BIT_RATE)
                        muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also {
                            track = it.addTrack(fmt); it.start()
                        }
                    }
                    if (buf.capacity() < f.payload.size) buf = ByteBuffer.allocate(f.payload.size)
                    buf.clear(); buf.put(f.payload); buf.flip()
                    info.set(0, f.payload.size, RecorderClock.frameTimeUs(frames, f.sampleRate), MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer!!.writeSampleData(track, buf, info)
                    frames++
                }
            }
            // stop() writes the moov atom: if it fails the M4A is unplayable and the .part must be kept.
            muxer?.stop()
        } finally {
            runCatching { muxer?.release() }
        }
        return frames
    }

    companion object {
        val RELATIVE_PATH = Environment.DIRECTORY_RECORDINGS + "/Kirok/"
    }
}

/** §5.3 recovery: sessions left RECORDING/PAUSED/FINALIZING by a dead process are finalized on app start. */
object RecorderRecovery {
    /** One finalize at a time: the service's own and a recovery pass work on the same files. */
    val lock = Mutex()
    private const val RETRY_DELAY_MS = 5_000L
    private const val STUCK_WAIT_MS = 60_000L
    /** Recorder threads that did not stop in time, by session: they may still be writing their `.part`. */
    private val stuck = ConcurrentHashMap<Long, Thread>()

    fun stillWriting(sessionId: Long, thread: Thread) {
        stuck[sessionId] = thread
    }

    /** At the start of the process and whenever the app is opened again: it may live on for days after a failed save. */
    suspend fun run(context: Context) {
        if (RecorderService.running) return
        val dao = context.graph.db.recorderSessions()
        pass(lock, { dao.unfinished() }, { busy(it.id) }) { M4aFinalizer(context).finalize(it, recovered = true) }
    }

    /** Once, a little after a stop that could not save: the same recording again, not as a recovered one. */
    suspend fun retry(context: Context, sessionId: Long) {
        delay(RETRY_DELAY_MS)
        stuck[sessionId]?.let { t -> withContext(Dispatchers.IO) { t.join(STUCK_WAIT_MS) } }
        val dao = context.graph.db.recorderSessions()
        pass(lock, { dao.unfinished().filter { it.id == sessionId } }, { busy(it.id) }) { M4aFinalizer(context).finalize(it, recovered = false) }
    }

    private fun busy(sessionId: Long) =
        RecorderService.running || RecorderService.currentSessionId == sessionId || stuck[sessionId]?.isAlive == true

    /** [unfinished] is read under [lock], so a pass that waited does not repeat what the one before has finished. */
    internal suspend fun <S> pass(lock: Mutex, unfinished: suspend () -> List<S>, busy: (S) -> Boolean, finalize: suspend (S) -> Unit) =
        lock.withLock {
            for (s in unfinished()) {
                if (busy(s)) continue
                try {
                    finalize(s)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Kept by the finalize flow for the next pass.
                } catch (_: OutOfMemoryError) {
                }
            }
        }
}

/**
 * The finalize order (§5.3/§5.4) without Android types, so the "never lose the original" rule is unit-tested
 * (review P1): the `.part` file and the recovery session are released ([Steps.finish]) only after the muxer
 * stopped cleanly AND exactly one MediaStore row was published (IS_PENDING=0). Any failure → [Steps.keep] and
 * [Incomplete] is thrown; recovery repeats the idempotent steps ([RecorderRecovery]).
 */
object FinalizeFlow {
    data class Existing(val id: Long, val durationMs: Long, val detected: Boolean)
    data class Outcome(val recordingId: Long?, val durationMs: Long)
    class Incomplete(message: String, cause: Throwable? = null) : Exception(message, cause)

    interface Steps {
        val pendingUri: String?
        suspend fun existingRow(uri: String): Existing?
        fun partExists(): Boolean
        /** Number of frames written; throws when the muxer could not be stopped (unfinished MP4). */
        fun mux(): Long
        fun deletePending(uri: String)
        suspend fun createPending(): String
        /** Copies the M4A into the MediaStore item; returns its SHA-256. */
        fun writeAndHash(uri: String): String
        suspend fun insertRow(uri: String, sha: String, durationMs: Long): Long
        /** IS_PENDING=0; returns the number of rows updated. */
        fun publish(uri: String): Int
        suspend fun queueOrSkip(id: Long, durationMs: Long)
        /** Session DONE, moments moved, temp files (.part, .m4a) deleted. */
        suspend fun finish(recordingId: Long?, durationMs: Long)
        /** Keep the .part and the unfinished session for recovery. */
        suspend fun keep()
    }

    suspend fun run(steps: Steps): Outcome {
        // Crash between "row inserted" and "published": only publishing (and the queue decision) is left.
        steps.pendingUri?.let { pending ->
            steps.existingRow(pending)?.let { row ->
                publishOrKeep(steps, pending)
                if (row.detected) steps.queueOrSkip(row.id, row.durationMs)
                steps.finish(row.id, row.durationMs)
                return Outcome(row.id, row.durationMs)
            }
        }
        val frames = if (steps.partExists()) {
            try { steps.mux() } catch (e: Exception) { steps.keep(); throw Incomplete("muxer failed", e) }
        } else 0L
        val durationMs = RecorderClock.durationMs(frames)
        if (frames == 0L) {
            // Nothing recorded (stopped immediately / no readable frame in the part): no file, no row.
            steps.pendingUri?.let(steps::deletePending)
            steps.finish(null, 0)
            return Outcome(null, 0)
        }
        val id = try {
            val inherited = steps.pendingUri
            var uri = inherited ?: steps.createPending()
            val sha = try {
                steps.writeAndHash(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The item left by an earlier attempt may be gone (MediaStore drops old pending items): use a new one.
                if (inherited == null) throw e
                steps.deletePending(uri)
                uri = steps.createPending()
                steps.writeAndHash(uri)
            }
            val id = steps.insertRow(uri, sha, durationMs)
            publishOrKeep(steps, uri)
            id
        } catch (e: Incomplete) {
            throw e
        } catch (e: Exception) {
            steps.keep(); throw Incomplete("saving the recording failed", e)
        }
        steps.queueOrSkip(id, durationMs)
        steps.finish(id, durationMs)
        return Outcome(id, durationMs)
    }

    private suspend fun publishOrKeep(steps: Steps, uri: String) {
        val updated = try { steps.publish(uri) } catch (e: Exception) { steps.keep(); throw Incomplete("publish failed", e) }
        if (updated != 1) { steps.keep(); throw Incomplete("publish updated $updated rows") }
    }
}
