package io.github.stopthinkingman.kirok

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarOutcome
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizeStep
import io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceDiarizer
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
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

/**
 * M3 gate on a device: `files/e2e/meeting.wav` and `meeting.json` from `scripts/make-meeting.py`, through the decoder, the
 * spool and the models of the app. One made-up word per half second of speech; no recording or transcript is stored.
 */
@RunWith(AndroidJUnit4::class)
class MeetingSeparationTest {
    @Test fun threeSpeakersOfTheMeeting() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val wav = File(context.filesDir, "e2e/meeting.wav"); val truth = File(context.filesDir, "e2e/meeting.json")
        assumeTrue("no meeting", wav.isFile && truth.isFile)
        val models = OnDeviceDiarizer.from((context.applicationContext as KirokApp).graph.sttModels)
        assumeTrue("no models", models != null)
        val turns = Json.parseToJsonElement(truth.readText()).jsonObject["turns"]!!.jsonArray.map { it.jsonObject }
            .map { Triple(it["speaker"]!!.jsonPrimitive.content, it["startMs"]!!.jsonPrimitive.long, it["endMs"]!!.jsonPrimitive.long) }
        val words = turns.flatMap { (_, from, to) -> (from until to - 250 step 500).map { TranscriptWord("말", it, minOf(it + 500, to)) } }
        val who = turns.flatMap { (s, from, to) -> (from until to - 250 step 500).map { s } }
        val spool = PcmSpool(File(context.cacheDir, "meeting-test"))
        val key = PcmSpool.postKey(0)
        val t0 = System.nanoTime()
        try {
            DiarizeStep.fill(spool, key) { codec, w -> AudioStreamDecoder(context).decode("file://${wav.absolutePath}", 1600, codec) { w.write(it) } }
            val decoded = System.nanoTime()
            val out = DiarizeStep.run(spool, key, words) { models!!.process(it, 0, DiarizationRules.DEFAULT_THREADS) }
            val end = System.nanoTime()
            assertTrue("$out", out is DiarOutcome.Assigned)
            val got = (out as DiarOutcome.Assigned).words.map { it.speaker }
            // Every found speaker counts as the person it was mostly given to.
            val person = got.indices.groupBy { got[it] }.mapValues { (_, at) -> at.groupingBy { who[it] }.eachCount().maxByOrNull { it.value }!!.key }
            val right = got.indices.count { person[got[it]] == who[it] } * 100 / got.size
            val seconds = (end - t0) / 1_000_000_000
            inst.sendStatus(0, Bundle().apply {
                putString("stream", "\nMEETING|speakers=${got.distinct().size}|right=$right%|decode_s=${(decoded - t0) / 1_000_000_000}|total_s=$seconds\n")
            })
            assertEquals(turns.distinctBy { it.first }.size, got.distinct().size)
            assertTrue("$right%", right >= 85)
            assertTrue("$seconds s", seconds <= 12 * 60)
        } finally {
            spool.delete(key)
        }
    }
}
