package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.stt.PieceSpeakers
import io.github.stopthinkingman.kirok.network.stt.SpeakerPiece
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
import io.github.stopthinkingman.kirok.report.*
import io.github.stopthinkingman.kirok.voice.PieceVoices
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CancellationException

/** A transcript without speakers is no failure; what nobody expected on the way to them is one, and changes nothing else. */
class ReportPieceSpeakersTest {
    @get:Rule val tmp = TemporaryFolder()
    private var n = 0
    private val words = listOf(TranscriptWord("w", 0, 500, "speaker_1"))
    private val pieces = listOf(SpeakerPiece(0, 60_000, words), SpeakerPiece(60_000, 120_000, words))

    private fun reports() = ReportSamples.reports(File(tmp.root, "reports${n++}")).apply { turnOn() }
    private fun waiting(limitMs: Long = 5_000, matcher: PieceSpeakers): List<Report> {
        val r = reports()
        ReportSamples.installed(r) { runBlocking { assertNull(PieceSpeakers.within(matcher, 1, pieces, limitMs)) } }
        return r.waiting()
    }

    @Test fun theUnexpectedIsReported() {
        for (e in listOf(IllegalStateException("x"), IOException("x"), IllegalArgumentException("x"), UnsatisfiedLinkError("x"))) {
            val r = waiting { _, _ -> throw e }.single()
            assertEquals("$e", ReportDomain.DIARIZE to ReportCode.FAILED, r.domain to r.code)
            assertEquals(e.javaClass.name, r.exceptions.first().value)
        }
    }

    @Test fun whatWasToBeExpectedIsNot() {
        for (e in listOf(OutOfMemoryError(), RuntimeException(OutOfMemoryError()), CancellationException(), FileNotFoundException("x")))
            assertEquals("$e", emptyList<Report>(), waiting { _, _ -> throw e })
        assertEquals("not possible here, or not certain", emptyList<Report>(), waiting { _, _ -> null })
        assertEquals("an answer that does not fit", emptyList<Report>(), waiting { _, _ -> listOf(listOf("speaker_1")) })
    }

    /** Nobody waits any more, and what the native code says to being stopped is no news. */
    @Test fun tooLateIsNoFailure() {
        val r = reports()
        val over = CompletableDeferred<Unit>()
        val matcher = PieceSpeakers { _, _ -> try { Thread.sleep(400); throw IllegalStateException("x") } finally { over.complete(Unit) } }
        ReportSamples.installed(r) { runBlocking { assertNull(PieceSpeakers.within(matcher, 1, pieces, 50)); over.await(); delay(200) } }
        assertEquals(emptyList<Report>(), r.waiting())
    }

    /** From loading the model until it is given back: all of it is native, and may end the process. */
    @Test fun theStageOfTheMatching() {
        val dir = File(tmp.root, "reports"); val r = ReportSamples.reports(dir); r.turnOn()
        fun stage() = ReportStage.entries[File(dir, "stage").readBytes().single().toInt()]
        val seen = linkedMapOf<String, ReportStage>()
        val phone = object : PieceVoices.Env {
            override suspend fun open(): PieceVoices.Voices {
                seen["open"] = stage()
                return object : PieceVoices.Voices {
                    override fun embed(samples: FloatArray) = floatArrayOf(1f, 0f).also { seen["embed"] = stage() }
                    override fun close() { seen["close"] = stage() }
                }
            }
            override suspend fun decode(id: Long, out: PcmSpool.Writer): Boolean { seen["decode"] = stage(); repeat(120) { out.write(FloatArray(16_000)) }; return true }
            override suspend fun people() = 0
            override suspend fun released() { seen["released"] = stage() }
            override fun usableSpace() = Long.MAX_VALUE
        }
        val long = (0 until 2).map { p -> SpeakerPiece(p * 60_000L, (p + 1) * 60_000L, (0 until 100).map { TranscriptWord("w", it * 500L, it * 500L + 500, "speaker_1") }) }
        ReportSamples.installed(r) { runBlocking { PieceVoices(File(tmp.root, "match"), phone, Mutex()).match(1, long) } }
        assertEquals(setOf("open", "decode", "embed", "close", "released"), seen.keys)
        assertEquals(mapOf("released" to ReportStage.IDLE), seen.filterValues { it != ReportStage.VOICE_EMBED })
        assertEquals(ReportStage.IDLE, stage())
    }
}
