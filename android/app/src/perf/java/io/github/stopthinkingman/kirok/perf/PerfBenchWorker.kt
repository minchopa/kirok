package io.github.stopthinkingman.kirok.perf

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.KirokApp
import io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder
import io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceDiarizer
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
import io.github.stopthinkingman.kirok.util.PerfLog
import io.github.stopthinkingman.kirok.worker.Notifications
import kotlinx.coroutines.delay
import java.io.File

/**
 * K4 diarization thread sweep on one sample: decodes it once to a PCM spool, then runs diarization alone with each
 * thread count, logging wall time, process CPU time and battery temperature (`PERF|bench|...`). Perf build only.
 */
class PerfBenchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        setForeground(
            ForegroundInfo(
                Notifications.PROGRESS_ID, Notifications.progress(applicationContext, "perf bench", "diarization"),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        )
        val app = applicationContext as KirokApp
        val name = inputData.getString("name") ?: "long60.m4a"
        if (inputData.getString("mode") == "decode") return decodeBench(app, name)
        if (inputData.getString("mode") == "asr") return asrBench(app)
        val threads = (inputData.getString("threads") ?: "1,2,4").split(',').map { it.trim().toInt() }
        val coolSec = inputData.getInt("coolSec", 180)
        val repeat = inputData.getInt("repeat", 1)
        val diarizer = OnDeviceDiarizer.from(app.graph.sttModels) ?: run {
            PerfLog.mark("bench_error", "no diarization models")
            return Result.failure()
        }
        val spool = PcmSpool(File(app.cacheDir, "perf-bench"))
        val id = "00000000-0000-0000-0000-00000000be7c"
        if (!spool.isComplete(id)) {
            val t0 = SystemClock.elapsedRealtime()
            val w = spool.open(id)
            w.use {
                AudioStreamDecoder(app).decode("file://${File(app.filesDir, "e2e/$name").absolutePath}") { c -> it.write(c) }
                it.finish()
            }
            PerfLog.mark("bench_pcm", "samples=${w.samples}|ms=${SystemClock.elapsedRealtime() - t0}")
        }
        val audio = FloatArray(spool.samples(id).toInt())
        spool.readInto(id, audio)
        val durationSec = audio.size / 16_000.0
        for (r in 1..repeat) for (n in threads) {
            val temp0 = batteryTemp()
            val c0 = android.os.Process.getElapsedCpuTime()
            val t0 = SystemClock.elapsedRealtime()
            val segs = diarizer.process(audio, 0, n).orEmpty()
            val wall = SystemClock.elapsedRealtime() - t0
            val cpu = android.os.Process.getElapsedCpuTime() - c0
            PerfLog.mark(
                "bench",
                "threads=$n|run=$r|wallMs=$wall|cpuMs=$cpu|rtf=${"%.3f".format(wall / 1000.0 / durationSec)}|" +
                    "tempStart=$temp0|tempEnd=${batteryTemp()}|segments=${segs.size}|speakers=${segs.map { it.speakerId }.distinct().size}",
            )
            delay(coolSec * 1000L)
        }
        PerfLog.mark("bench_done")
        return Result.success()
    }

    /**
     * R1 decode-only bench: decodes the sample with each decoder in turn (`decoders`, `repeat` rounds), logging wall,
     * app CPU, sample count and an FNV-1a hash of the int16 samples (`PERF|decbench|...`). The codec process CPU is
     * read by the host around each run.
     */
    private suspend fun decodeBench(app: KirokApp, name: String): Result {
        val uri = "file://${File(app.filesDir, "e2e/$name").absolutePath}"
        val decoders = (inputData.getString("decoders") ?: "mediacodec,rust").split(',').map { it.trim() }
        val coolSec = inputData.getInt("coolSec", 30)
        val repeat = inputData.getInt("repeat", 1)
        for (r in 1..repeat) for (d in decoders) {
            AudioStreamDecoder.forceMediaCodec = d == "mediacodec"
            PerfLog.mark("decbench_start", "decoder=$d|run=$r")
            var samples = 0L
            var hash = -0x340d631b7bdddcdbL
            val c0 = android.os.Process.getElapsedCpuTime()
            val t0 = SystemClock.elapsedRealtime()
            AudioStreamDecoder(app).decode(uri) { c ->
                for (i in c.indices) {
                    val v = Math.round(c[i] * 32768f).coerceIn(-32768, 32767)
                    hash = (hash xor (v and 0xffff).toLong()) * 0x100000001b3L
                }
                samples += c.size
            }
            val wall = SystemClock.elapsedRealtime() - t0
            val cpu = android.os.Process.getElapsedCpuTime() - c0
            PerfLog.mark("decbench", "decoder=$d|run=$r|wallMs=$wall|cpuMs=$cpu|samples=$samples|hash=${java.lang.Long.toHexString(hash)}")
            delay(coolSec * 1000L)
        }
        AudioStreamDecoder.forceMediaCodec = false
        PerfLog.mark("bench_done")
        return Result.success()
    }

    /**
     * R1 accuracy bench: transcribes every file named in `<external files>/perf-in/asr/list.txt` with each decoder
     * (file-major, decoders alternating) through the real OnDeviceEngine (`--es model`, else the default; diarization off) and appends
     * one JSON line per (file, decoder) to `<external files>/perf/asr-results.jsonl`. Already present pairs are
     * skipped, so a stopped run continues where it stopped.
     */
    private suspend fun asrBench(app: KirokApp): Result {
        val g = app.graph
        val ext = app.getExternalFilesDir(null) ?: return Result.failure()
        val inDir = File(ext, "perf-in/asr")
        val out = File(ext, "perf/asr-results.jsonl").apply { parentFile?.mkdirs() }
        val decoders = (inputData.getString("decoders") ?: "mediacodec,rust").split(',').map { it.trim() }
        val names = File(inDir, "list.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() }
        val done = if (out.isFile) out.readLines().mapNotNull {
            runCatching { org.json.JSONObject(it).let { j -> j.getString("file") + "|" + j.getString("decoder") } }.getOrNull()
        }.toHashSet() else HashSet()
        val modelId = inputData.getString("model") ?: g.sttCatalog.defaultModelId(io.github.stopthinkingman.kirok.BuildConfig.FLAVOR).orEmpty()
        val engine = io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceEngine(
            app, g.sttModels, modelId, io.github.stopthinkingman.kirok.BuildConfig.FLAVOR, diarizeEnabled = false,
        )
        val listener = object : io.github.stopthinkingman.kirok.network.gemini.TranscribeListener {
            var jobRef: String? = null
            override suspend fun onInteractionCreated(interactionId: String) { jobRef = interactionId }
        }
        PerfLog.mark("asrbench_start", "files=${names.size}|decoders=${decoders.joinToString(",")}|done=${done.size}|model=$modelId")
        for ((i, name) in names.withIndex()) for (d in decoders) {
            if ("$name|$d" in done) continue
            val f = File(inDir, name)
            AudioStreamDecoder.forceMediaCodec = d == "mediacodec"
            val probe = if (d == "mediacodec") -1 else runCatching {
                if (!io.github.stopthinkingman.kirok.network.stt.ondevice.RustAudio.available) -2
                else android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                    .use { io.github.stopthinkingman.kirok.network.stt.ondevice.RustAudio.nativeProbe(it.fd) }
            }.getOrDefault(-3)
            val uri = "file://${f.absolutePath}"
            val src = io.github.stopthinkingman.kirok.network.gemini.AudioSource(name, "audio/*", f.length(), { f.inputStream() }, uri)
            val t0 = SystemClock.elapsedRealtime()
            val j = org.json.JSONObject().put("file", name).put("decoder", d).put("probe", probe)
            try {
                val t = engine.transcribe(src, io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions(durationMs = 0), listener)
                j.put("text", t.text).put("words", t.words.size)
            } catch (e: Exception) {
                j.put("error", "${e.javaClass.simpleName}: ${e.message}")
            } finally {
                listener.jobRef?.let { runCatching { engine.deleteRemote(it) } }
                listener.jobRef = null
            }
            j.put("ms", SystemClock.elapsedRealtime() - t0).put("model", modelId)
            j.put("peakKb", File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmHWM") }?.filter(Char::isDigit)?.toLongOrNull() ?: -1)
            out.appendText(j.toString() + "\n")
            PerfLog.mark("asr", "i=$i|file=$name|decoder=$d|probe=$probe|ms=${j.getLong("ms")}|err=${j.optString("error")}")
        }
        AudioStreamDecoder.forceMediaCodec = false
        PerfLog.mark("asrbench_done")
        return Result.success()
    }

    private fun batteryTemp(): Int =
        applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
}
