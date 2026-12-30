package io.github.stopthinkingman.kirok.perf

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import io.github.stopthinkingman.kirok.KirokApp
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.util.PerfLog
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.launch
import java.io.File

/**
 * Perf-build-only trigger (scripts/perf-run.sh), started by the shell (DUMP permission). An invisible activity,
 * because this device's vendor policy refuses to start a process for a static broadcast receiver:
 * `am start -n <pkg>/io.github.stopthinkingman.kirok.perf.PerfActivity -a queue --es name long60.m4a ...`
 * Queues a sample from `files/e2e` through the real transcription worker, like OnDeviceE2ETest.queueJob.
 */
class PerfActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext as KirokApp
        val intent = intent
        if (intent.action == "dropspool") {
            // Synchronous, before WorkManager restarts a force-stopped job: exercises the "rebuild PCM only" resume.
            val n = File(app.cacheDir, "stt-pcm").listFiles()?.count { it.delete() } ?: 0
            PerfLog.mark("spool_dropped", "files=$n")
        }
        finish()
        app.appScope.launch {
            try {
                when (intent.action) {
                    "queue" -> queue(app, intent)
                    "dump" -> dump(app, intent)
                    "dropspool" -> Unit
                    // Copies `<external files>/perf-in/<name>` (adb push) to `files/e2e/<name>`.
                    "import" -> {
                        val name = File(intent.getStringExtra("name") ?: "").name
                        val src = File(app.getExternalFilesDir(null), "perf-in/$name")
                        val dst = File(app.filesDir, "e2e/$name").apply { parentFile?.mkdirs() }
                        if (name.isNotEmpty() && src.isFile) src.copyTo(dst, overwrite = true)
                        PerfLog.mark("imported", "name=$name|bytes=${if (dst.isFile) dst.length() else -1}")
                    }
                    // Takes a sample's row out of the queue (SKIPPED) so a later `queue` of another sample runs alone.
                    "park" -> {
                        val name = File(intent.getStringExtra("name") ?: "").name
                        val rec = app.graph.recordings.findByUri("file://${File(app.filesDir, "e2e/$name").absolutePath}")
                        rec?.let { r -> app.graph.recordings.update(r.id) { it.copy(state = RecordingState.SKIPPED, stateReason = "perf park") } }
                        PerfLog.mark("parked", "name=$name|row=${rec?.id}")
                    }
                    // Removes a test sample this harness added: its recording row (the app's own delete path, purged
                    // at once) and its `files/e2e/<name>` file. Only for files under files/e2e.
                    "forget" -> {
                        val name = File(intent.getStringExtra("name") ?: "").name
                        val media = File(app.filesDir, "e2e/$name")
                        val rec = if (name.isEmpty()) null else app.graph.recordings.findByUri("file://${media.absolutePath}")
                        if (rec != null) {
                            app.graph.recordings.deleter.softDelete(listOf(rec.id))
                            app.graph.recordings.deleter.purge(listOf(rec.id))
                        }
                        val removed = name.isNotEmpty() && media.isFile && media.delete()
                        PerfLog.mark("forgot", "name=$name|row=${rec?.id}|file=$removed")
                    }
                    // Restarts the transcription queue (after `am force-stop`, for the checkpoint resume check).
                    "kick" -> {
                        WorkScheduler.enqueueTranscribe(app)
                        PerfLog.mark("kicked")
                    }
                    "diarbench" -> {
                        val data = androidx.work.workDataOf(
                            "name" to (intent.getStringExtra("name") ?: "long60.m4a"),
                            "threads" to (intent.getStringExtra("threads") ?: "1,2,4"),
                            "coolSec" to intent.getIntExtra("coolSec", 180),
                            "repeat" to intent.getIntExtra("repeat", 1),
                            "mode" to (intent.getStringExtra("mode") ?: "diar"),
                            "model" to intent.getStringExtra("model"),
                            "decoders" to (intent.getStringExtra("decoders") ?: "mediacodec,rust"),
                        )
                        androidx.work.WorkManager.getInstance(app).enqueueUniqueWork(
                            "perf-bench", androidx.work.ExistingWorkPolicy.REPLACE,
                            androidx.work.OneTimeWorkRequestBuilder<PerfBenchWorker>().setInputData(data).build(),
                        )
                        PerfLog.mark("bench_queued")
                    }
                    else -> PerfLog.mark("receiver_unknown", "action=${intent.action}")
                }
            } catch (e: Exception) {
                PerfLog.mark("receiver_error", "${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** Writes the sample's stored transcript JSON to `<external files>/perf/<name>.transcript.json` (adb pull). */
    private suspend fun dump(app: KirokApp, intent: Intent) {
        val name = intent.getStringExtra("name") ?: "long60.m4a"
        val rec = app.graph.recordings.findByUri("file://${File(app.filesDir, "e2e/$name").absolutePath}")
        val json = rec?.transcriptJson
        val dir = File(app.getExternalFilesDir(null), "perf").apply { mkdirs() }
        val out = File(dir, "$name.transcript.json")
        if (json == null) out.delete() else out.writeText(json)
        PerfLog.mark("dumped", "name=$name|state=${rec?.state}|reason=${rec?.stateReason}|bytes=${json?.length}|path=${out.absolutePath}")
    }

    private suspend fun queue(app: KirokApp, intent: Intent) {
        val g = app.graph
        val name = intent.getStringExtra("name") ?: "long60.m4a"
        val mime = intent.getStringExtra("mime") ?: "audio/mp4"
        val durationMs = intent.getLongExtra("durationMs", 3_605_800L)
        val diarize = intent.getBooleanExtra("diarize", true)
        // R1 A/B: --es decoder mediacodec forces MediaCodec; anything else lets the Rust core take supported files.
        val decoder = intent.getStringExtra("decoder") ?: "auto"
        io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder.forceMediaCodec = decoder == "mediacodec"
        val media = File(app.filesDir, "e2e/$name")
        if (!media.isFile) {
            PerfLog.mark("queue_error", "missing=$name")
            return
        }
        val modelId = intent.getStringExtra("model") ?: g.sttCatalog.defaultModelId(io.github.stopthinkingman.kirok.BuildConfig.FLAVOR).orEmpty()
        g.settings.setSttOnDeviceModel(modelId)
        g.settings.setOnDeviceDiarize(diarize)
        g.settings.setOnDeviceDiarizeSpeakers(0)
        g.settings.setOnDeviceChargeOnly(false)
        g.settings.selectEngine(SttEngineId.ON_DEVICE)
        File(app.filesDir, "stt-jobs").listFiles()?.forEach { it.delete() }
        val uri = "file://${media.absolutePath}"
        val existing = g.recordings.findByUri(uri)
        val base = RecordingEntity(
            mediaUri = uri, displayName = name, mimeType = mime, source = RecordingSource.VOICE,
            sizeBytes = media.length(), durationMs = durationMs, dateAddedSec = System.currentTimeMillis() / 1000,
            state = RecordingState.QUEUED, autoEligible = false, transcriptText = null, interactionId = null,
            attempts = 0, costMicros = 0, updatedAtMs = System.currentTimeMillis() - 1_000,
        )
        val id = if (existing != null) {
            g.recordings.update(existing.id) { base.copy(id = existing.id, createdAtMs = existing.createdAtMs) }
            existing.id
        } else {
            g.recordings.insert(base)
        }
        WorkScheduler.enqueueTranscribe(app, androidx.work.ExistingWorkPolicy.REPLACE)
        PerfLog.mark("queued", "name=$name|row=$id|diarize=$diarize|model=$modelId|decoder=$decoder")
    }
}
