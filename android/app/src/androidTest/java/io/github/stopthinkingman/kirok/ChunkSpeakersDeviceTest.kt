package io.github.stopthinkingman.kirok

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizeStep
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
import io.github.stopthinkingman.kirok.voice.ChunkSpeakers
import io.github.stopthinkingman.kirok.voice.VoiceEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * How long the speakers of all chunks take on a device: `files/e2e/chunks.m4a`, `chunks.json` (`scripts/make-meeting.py`) and
 * the CAM++ model as `files/e2e/campplus.onnx`, through the decoder and the embedder of the app. The recording is decoded once
 * into the spool and the stretches are read from it: `VoiceAudio.extract` takes about 1.3 s for each on the test tablet
 * (estimated from the log). Chunks of five minutes, every one with numbers of its own. `-e speech 20000,40000` tries other
 * amounts of speech, `-e codec true` the decoder of the platform. No vector is stored.
 */
@RunWith(AndroidJUnit4::class)
class ChunkSpeakersDeviceTest {
    @Test fun longMeetingInTime() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = File(inst.targetContext.filesDir, "e2e")
        val audio = File(dir, "chunks.m4a"); val truth = File(dir, "chunks.json"); val model = File(dir, "campplus.onnx")
        assumeTrue("no meeting or model", audio.isFile && truth.isFile && model.isFile)
        val turns = Json.parseToJsonElement(truth.readText()).jsonObject["turns"]!!.jsonArray.map { it.jsonObject }
            .map { Triple(it["speaker"]!!.jsonPrimitive.content, it["startMs"]!!.jsonPrimitive.long, it["endMs"]!!.jsonPrimitive.long) }
        val people = turns.map { it.first }.distinct()
        val byChunk = turns.groupBy { it.second / CHUNK_MS }.toSortedMap()
        val chunks = byChunk.map { (c, said) ->
            ChunkSpeakers.Chunk(c * CHUNK_MS, said.flatMap { (who, from, to) ->
                val label = "speaker_${(people.indexOf(who) + c) % people.size + 1}"
                (from until to - 250 step 500).map { TranscriptWord("말", it - c * CHUNK_MS, minOf(it + 500, to) - c * CHUNK_MS, label) }
            })
        }
        val who = byChunk.values.flatten().flatMap { (s, from, to) -> (from until to - 250 step 500).map { s } }
        val limits = InstrumentationRegistry.getArguments().getString("speech")?.split(',')?.map { ChunkSpeakers.Limits(speechMs = it.toLong()) } ?: listOf(ChunkSpeakers.Limits())
        val codec = InstrumentationRegistry.getArguments().getString("codec") == "true"
        val spool = PcmSpool(File(inst.targetContext.cacheDir, "chunks-test")); val key = PcmSpool.postKey(0)
        for (l in limits) {
            var vector = 0L; var spans = 0; var speech = 0L; val decoded: Long
            val t0 = System.nanoTime()
            val got = try {
                DiarizeStep.fill(spool, key) { again, w -> AudioStreamDecoder(inst.targetContext).decode("file://${audio.absolutePath}", 1600, codec || again) { w.write(it) } }
                decoded = System.nanoTime() - t0
                RandomAccessFile(spool.file(key), "r").use { pcm -> VoiceEmbedder.open(model.toPath()).use { embedder ->
                    ChunkSpeakers.match(chunks, limits = l) { from, to ->
                        val a = System.nanoTime()
                        embedder.embedSamples(samples(pcm, from, to)).also { vector += System.nanoTime() - a; spans++; speech += to - from }
                    }
                } }
            } finally {
                spool.delete(key)
            }
            val seconds = (System.nanoTime() - t0) / 1e9
            val speakers = got?.mapNotNull { it.speaker }?.distinct()?.size
            inst.sendStatus(0, Bundle().apply {
                putString("stream", "\nCHUNKS|speech=${l.speechMs}|chunks=${chunks.size}|spans=$spans|speech_s=${speech / 1000}|decode_s=%.1f|vector_s=%.1f|total_s=%.1f|speakers=$speakers\n".format(decoded / 1e9, vector / 1e9, seconds))
            })
            val pairs = got!!.mapIndexedNotNull { i, w -> w.speaker?.let { it to who[i] } }.distinct()
            assertEquals("one speaker, one person", pairs.size, pairs.map { it.first }.distinct().size)
            assertTrue("$seconds s", seconds <= 120)
        }
    }

    private fun samples(pcm: RandomAccessFile, from: Long, to: Long): FloatArray {
        val bytes = ByteArray(((to - from) * 32).toInt())
        pcm.seek(from * 32); pcm.readFully(bytes)
        val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(shorts.remaining()) { shorts.get(it) / 32768f }
    }

    private companion object { const val CHUNK_MS = 300_000L }
}
