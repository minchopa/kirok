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

    private fun batteryTemp(): Int =
        applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
}
