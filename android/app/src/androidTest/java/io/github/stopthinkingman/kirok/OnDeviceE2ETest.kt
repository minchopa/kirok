package io.github.stopthinkingman.kirok

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceEngine
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpoint
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpointStore
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Real-device M1 checks. Models and the 60-minute Korean sample are pushed outside the repository to
 * `files/g1` / `files/stt-models` / `files/e2e`; when absent the tests skip.
 */
@RunWith(AndroidJUnit4::class)
class OnDeviceE2ETest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as KirokApp
    private val g get() = app.graph
    private val modelId get() = g.sttCatalog.defaultModelId(BuildConfig.FLAVOR).orEmpty()
    private fun modelsReady() = g.sttModels.isReady(modelId)

    @Test
    fun engineTranscribesAndResumesFromCheckpoint() = runBlocking {
        assumeTrue("on-device model not prepared", modelsReady())
        val wav = File(context.filesDir, "g1/samples/call1.wav")
        assumeTrue("sample wav missing", wav.isFile)
        val engine = OnDeviceEngine(context, g.sttModels, modelId, BuildConfig.FLAVOR)
        val audio = AudioSource("call1.wav", "audio/wav", wav.length(), { wav.inputStream() }, uri = "file://${wav.absolutePath}")
        var interaction: String? = null
        val listener = object : TranscribeListener {
            override suspend fun onInteractionCreated(interactionId: String) { interaction = interactionId }
        }
        val t0 = System.nanoTime()
        val t = engine.transcribe(audio, TranscriptionOptions(durationMs = 9050), listener)
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("E2E|short|ms=$ms|engine=${t.engine}|usage=${t.usageMicros}|words=${t.words.size}|diarized=${t.diarized}|speakers=${t.speakers}|text=${t.text}")
        println("E2E|short|first=${t.words.firstOrNull()}|last=${t.words.lastOrNull()}")
        assertTrue(t.text.isNotBlank())
        assertTrue(t.words.isNotEmpty())
        assertEquals("ondevice:$modelId", t.engine)
        assertEquals(0L, t.usageMicros)
        assertTrue(interaction.orEmpty().startsWith("dev:"))
        assertTrue(t.words.all { it.startMs >= 0 && it.endMs >= it.startMs && it.endMs <= 12_000 })
        assertTrue("sample text should contain speech: ${t.text}", t.text.contains("죄송") || t.text.contains("잘"))

        val jobId = "11111111-2222-3333-4444-555555555555"
        val store = SttCheckpointStore(File(context.filesDir, "stt-jobs"))
        store.save(SttCheckpoint(jobId = jobId, modelId = modelId, processedUntilMs = 2000, text = "미리", words = listOf(TranscriptWord("미리", 0, 1500))))
        val resumed = engine.resume("dev:$jobId", null, listener, audio)
        println("E2E|resume|words=${resumed.words.size}|text=${resumed.text}")
        assertTrue(resumed.text.startsWith("미리"))
        assertTrue(resumed.text.length > 6)
        assertTrue("checkpoint kept until the transcript is stored", store.exists(jobId))
        engine.deleteRemote("dev:$jobId")
        assertNull(store.load(jobId))
    }

    /**
     * M3 beta check: 2- and 3-speaker Korean clips (concatenated public sample speakers, pushed to `files/e2e`)
     * are diarized with automatic speaker count; with diarization off the transcript carries no speakers.
     */
    @Test
    fun diarizesMultiSpeakerSamples() = runBlocking {
        assumeTrue("on-device model not prepared", modelsReady())
        val listener = object : TranscribeListener {}
        for ((name, expected) in listOf("diar2.wav" to 2, "diar3.wav" to 3)) {
            val wav = File(context.filesDir, "e2e/$name")
            assumeTrue("$name missing", wav.isFile)
            val audio = AudioSource(name, "audio/wav", wav.length(), { wav.inputStream() }, uri = "file://${wav.absolutePath}")
            val durationMs = (wav.length() - 44) / 32
            // mode: "auto" (speaker count 0), "fixed" (the known count), "off" (diarization disabled)
            for (mode in listOf("auto", "fixed", "off")) {
                val engine = OnDeviceEngine(
                    context, g.sttModels, modelId, BuildConfig.FLAVOR,
                    diarizeEnabled = mode != "off", diarizeSpeakers = if (mode == "fixed") expected else 0,
                )
                val t0 = System.nanoTime()
                val t = engine.transcribe(audio, TranscriptionOptions(durationMs = durationMs), listener)
                val ms = (System.nanoTime() - t0) / 1_000_000
                // Word-level speaker runs: "speaker_1@0.4s" each time the label changes.
                val turns = t.words.filterIndexed { i, w -> i == 0 || t.words[i - 1].speaker != w.speaker }
                    .joinToString(" | ") { "${it.speaker}@${"%.1f".format(it.startMs / 1000.0)}s" }
                println("E2E|diar|$name|mode=$mode|ms=$ms|diarized=${t.diarized}|speakers=${t.speakers.size}|expected=$expected|turns=$turns")
                when (mode) {
                    "off" -> assertTrue(!t.diarized && t.speakers.isEmpty())
                    "fixed" -> assertEquals("$name speakers ${t.speakers}", expected, t.speakers.size)
                    else -> assertTrue("$name not diarized", t.diarized && t.speakers.isNotEmpty())
                }
            }
        }
    }


    @Test
    fun diarizationSeparatesTwoVoices() = runBlocking {
        assumeTrue("on-device model not prepared", modelsReady())
        val wav = File(context.filesDir, "g1/samples/two_speakers.wav")
        assumeTrue("two-speaker wav missing", wav.isFile)
        g.settings.setOnDeviceDiarize(true)
        g.settings.setOnDeviceDiarizeSpeakers(0)
        val engine = OnDeviceEngine(context, g.sttModels, modelId, BuildConfig.FLAVOR, diarizeEnabled = true, diarizeSpeakers = 0)
        val audio = AudioSource("two.wav", "audio/wav", wav.length(), { wav.inputStream() }, uri = "file://${wav.absolutePath}")
        val listener = object : TranscribeListener {}
        val t = engine.transcribe(audio, TranscriptionOptions(durationMs = (wav.length() / 32) * 1000), listener)
        println("E2E|diarize|diarized=${t.diarized}|speakers=${t.speakers}|words=${t.words.size}|textLen=${t.text.length}")
        println("E2E|diarize|counts=" + t.words.groupingBy { it.speaker ?: "none" }.eachCount())
        assertTrue("diarized flag missing", t.diarized)
        assertTrue("expected at least 2 speakers, got ${t.speakers}", t.speakers.size >= 2)
        assertTrue("every word should have a speaker", t.words.isNotEmpty() && t.words.all { it.speaker != null })
        // Fixed speaker count option should also load and return a diarized result.
        val fixed = OnDeviceEngine(context, g.sttModels, modelId, BuildConfig.FLAVOR, diarizeEnabled = true, diarizeSpeakers = 2)
        val t2 = fixed.transcribe(audio, TranscriptionOptions(durationMs = (wav.length() / 32) * 1000), listener)
        assertEquals("ondevice:$modelId", t2.engine)
        assertTrue(t2.diarized)
    }


    @Test
    fun diarizationHandlesThreeVoices() = runBlocking {
        assumeTrue("on-device model not prepared", modelsReady())
        val wav = File(context.filesDir, "g1/samples/three_speakers.wav")
        assumeTrue("three-speaker wav missing", wav.isFile)
        val engine = OnDeviceEngine(context, g.sttModels, modelId, BuildConfig.FLAVOR, diarizeEnabled = true, diarizeSpeakers = 0)
        val audio = AudioSource("three.wav", "audio/wav", wav.length(), { wav.inputStream() }, uri = "file://${wav.absolutePath}")
        val t = engine.transcribe(audio, TranscriptionOptions(durationMs = (wav.length() / 32) * 1000), object : TranscribeListener {})
        println("E2E|diarize3|diarized=${t.diarized}|speakers=${t.speakers}|counts=" + t.words.groupingBy { it.speaker ?: "none" }.eachCount())
        assertTrue(t.diarized)
        assertTrue("expected at least 2 speakers, got ${t.speakers}", t.speakers.size >= 2)
        assertTrue(t.words.all { it.speaker != null })
    }

    @Test
    fun catalogMatchesDistributionFlavor() {
        val catalog = g.sttCatalog
        val visible = catalog.visibleModels(BuildConfig.FLAVOR).map { it.id }
        if (BuildConfig.FLAVOR == "play") {
            assertTrue("play must hide SenseVoice", "sense-voice-2024-07-17" !in visible)
            assertTrue("nemotron-3.5-asr-streaming-0.6b" in visible)
        } else {
            assertTrue("github must show SenseVoice", "sense-voice-2024-07-17" in visible)
        }
        assertTrue("parakeet v3 must stay hidden", "parakeet-tdt-0.6b-v3" !in visible)
        assertEquals(if (BuildConfig.FLAVOR == "play") "nemotron-3.5-asr-streaming-0.6b" else "sense-voice-2024-07-17", catalog.defaultModelId(BuildConfig.FLAVOR))
    }

    @Test
    fun setupLongJob() = queueJob("long60.m4a", "audio/mp4", 3_605_800, diarize = false, clearCheckpoints = true)

    /** Queues the 3-speaker clip through the real worker with diarization on, for the detail-screen check. */
    @Test
    fun setupDiarJob() = queueJob("diar3.wav", "audio/wav", 63_016, diarize = true, clearCheckpoints = false)

    private fun queueJob(name: String, mime: String, durationMs: Long, diarize: Boolean, clearCheckpoints: Boolean) = runBlocking {
        assumeTrue("on-device model not prepared", modelsReady())
        val media = File(context.filesDir, "e2e/$name")
        assumeTrue("$name missing", media.isFile)
        val uri = "file://${media.absolutePath}"
        g.settings.setSttOnDeviceModel(modelId)
        g.settings.setOnDeviceDiarize(diarize)
        g.settings.selectEngine(SttEngineId.ON_DEVICE)
        if (clearCheckpoints) File(context.filesDir, "stt-jobs").listFiles()?.forEach { it.delete() }
        val existing = g.recordings.findByUri(uri)
        val base = RecordingEntity(
            mediaUri = uri, displayName = name, mimeType = mime, source = RecordingSource.VOICE,
            sizeBytes = media.length(), durationMs = durationMs, dateAddedSec = System.currentTimeMillis() / 1000,
            state = RecordingState.QUEUED, autoEligible = false, transcriptText = null, interactionId = null,
            attempts = 0, costMicros = 0, updatedAtMs = System.currentTimeMillis() - 1_000,
        )
        if (existing != null) {
            g.recordings.update(existing.id) {
                base.copy(id = existing.id, createdAtMs = existing.createdAtMs)
            }
        } else {
            g.recordings.insert(base)
        }
        WorkScheduler.enqueueTranscribe(context, androidx.work.ExistingWorkPolicy.REPLACE)
        println("E2E|setup|$name|row=${g.recordings.findByUri(uri)?.id} ever=${existing?.id}")
    }

    @Test
    fun verifyLongJob() = runBlocking {
        val media = File(context.filesDir, "e2e/long60.m4a")
        val uri = "file://${media.absolutePath}"
        val rec = g.recordings.findByUri(uri)
        assertNotNull("long job row missing", rec)
        val json = Json { ignoreUnknownKeys = true }
        val t = rec!!.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
        println("E2E|verify|id=${rec.id}|state=${rec.state}|reason=${rec.stateReason}|cost=${rec.costMicros}|interaction=${rec.interactionId}|textLen=${rec.transcriptText?.length}|words=${t?.words?.size}|engine=${t?.engine}|last=${t?.words?.lastOrNull()}")
        assertTrue("unexpected state ${rec.state}", rec.state in setOf(RecordingState.SUMMARY_PENDING, RecordingState.TRANSCRIBED, RecordingState.DONE))
        assertEquals(0L, rec.costMicros)
        assertNotNull("transcriptJson missing", t)
        assertEquals("ondevice:$modelId", t!!.engine)
        assertTrue("empty transcript", t.text.isNotBlank())
        assertTrue("too few words: ${t.words.size}", t.words.size > 1_000)
        assertEquals(0L, t.usageMicros)
        assertTrue("last word not near end: ${t.words.last()}", t.words.last().endMs > 3_500_000L)
        assertNull("interaction should be cleared after success", rec.interactionId)
    }
}
