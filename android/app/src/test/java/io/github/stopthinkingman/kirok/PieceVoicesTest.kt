package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.stt.PieceSpeakers
import io.github.stopthinkingman.kirok.network.stt.SpeakerPiece
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
import io.github.stopthinkingman.kirok.voice.PieceVoices
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The matcher between the pieces and the voices: one decoding, times of the whole recording, one heavy job at a time. */
class PieceVoicesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val heavy = Mutex()
    private val dir by lazy { File(tmp.root, PieceVoices.DIR) }

    /** Who speaks is in the samples: the level says it. Two people take turns of seven seconds. */
    private fun level(ms: Long) = if (ms / 7_000 % 2 == 0L) 0.25f else -0.25f

    private inner class Phone(val durationMs: Long) : PieceVoices.Env {
        var model = true; var fast = true; var room = Long.MAX_VALUE
        var opened = 0; var closed = 0; var decoded = 0; var embedded = 0; var released = 0
        var onEmbed: () -> Unit = {}
        override suspend fun open(): PieceVoices.Voices? {
            if (!model) return null
            opened++
            return object : PieceVoices.Voices {
                override fun embed(samples: FloatArray): FloatArray {
                    embedded++; onEmbed()
                    assertTrue("held while it computes", heavy.isLocked)
                    assertTrue("one person in it", samples.all { it == samples[0] })
                    return if (samples[0] > 0) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
                }
                override fun close() { closed++ }
            }
        }
        override suspend fun decode(id: Long, out: PcmSpool.Writer): Boolean {
            decoded++
            if (!fast) return false
            for (t in 0 until durationMs step 100) out.write(FloatArray(1600) { level(t) })
            return true
        }
        override suspend fun people() = 0
        override suspend fun released() { released++ }
        override fun usableSpace() = room
    }

    /** Pieces of a minute, not cut where the turns are, with half a second between the turns; the labels change their meaning with every piece. */
    private fun pieces(n: Int) = (0 until n).map { p ->
        val start = p * 60_000L
        SpeakerPiece(start, start + 60_000, (0 until 120).filter { (start + it * 500L) % 7_000 != 0L }.map { i ->
            val at = i * 500L
            val first = level(start + at) > 0
            TranscriptWord("w", at, at + 500, if (i % 40 == 39) null else if (first == (p % 2 == 0)) "speaker_1" else "speaker_2")
        })
    }

    @Test fun theSamePersonHasOneNameInAllPieces() = runBlocking {
        val phone = Phone(240_000)
        val p = pieces(4)
        val got = PieceVoices(dir, phone, heavy).match(7, p)!!
        assertEquals(p.map { it.words.size }, got.map { it.size })
        for ((piece, names) in p.zip(got)) for ((w, name) in piece.words.zip(names)) {
            assertEquals(if (w.speaker == null) null else if (level(piece.startMs + w.startMs) > 0) "speaker_1" else "speaker_2", name)
        }
        assertEquals("decoded once", 1, phone.decoded)
        assertEquals(listOf(1, 1, 1), listOf(phone.opened, phone.closed, phone.released))
        assertFalse("nothing is left", dir.exists())
    }

    /** A word may run on after the end, and a piece may be empty. */
    @Test fun theEndOfTheRecordingAndAnEmptyPiece() = runBlocking {
        val p = pieces(2) + SpeakerPiece(120_000, 180_000, emptyList())
        val got = PieceVoices(dir, Phone(118_000), heavy).match(7, p)!!
        assertEquals(p.map { it.words.size }, got.map { it.size })
        assertTrue(got[1].last() != null || p[1].words.last().speaker == null)
    }

    @Test fun whatIsMissingEndsItAtOnce() = runBlocking {
        for ((name, change) in mapOf<String, Phone.() -> Unit>("model" to { model = false }, "a fast decoder" to { fast = false }, "room" to { room = 1_000_000 })) {
            val phone = Phone(240_000).apply(change)
            assertNull(name, PieceVoices(dir, phone, heavy).match(7, pieces(4)))
            assertEquals("$name: no vector", 0, phone.embedded)
            assertEquals(name, phone.opened, phone.closed)
            assertTrue(name, !heavy.isLocked && phone.released == 1 && !dir.exists())
        }
        assertEquals("nothing decoded without a model", 0, Phone(1).apply { model = false }.also { PieceVoices(dir, it, heavy).match(7, pieces(1)) }.decoded)
    }

    /** The caller goes on after its time, but the next heavy job waits for the native call that is still running. */
    @Test fun afterTheTimeNothingRunsBesideTheNextJob() = runBlocking {
        val phone = Phone(240_000)
        val inside = CompletableDeferred<Unit>()
        phone.onEmbed = { inside.complete(Unit); Thread.sleep(700) }
        val v = PieceVoices(dir, phone, heavy)
        assertNull(PieceSpeakers.within(v, 7, pieces(4), 300))
        assertTrue("it was at work", inside.isCompleted)
        assertTrue("still held", heavy.isLocked && phone.closed == 0 && phone.released == 0)
        withTimeout(3_000) { heavy.lock() }
        assertEquals("one call, then the end: model closed, file gone", listOf(1, 1), listOf(phone.embedded, phone.closed))
        assertFalse(dir.exists())
        heavy.unlock()
        withTimeout(3_000) { while (phone.released == 0) kotlinx.coroutines.delay(5) }
    }

    @Test fun itWaitsForAnotherHeavyJobOnlyAsLongAsThereIsTime() = runBlocking {
        val phone = Phone(240_000)
        val v = PieceVoices(dir, phone, heavy)
        heavy.lock()
        assertNull(PieceSpeakers.within(v, 7, pieces(4), 200))
        assertEquals(0, phone.opened)
        assertTrue("not let go for the other", heavy.isLocked)
        v.sweep()
        val later = launch { assertEquals(4, PieceSpeakers.within(v, 7, pieces(4), 5_000)!!.size) }
        yield(); heavy.unlock(); later.join()
    }

    @Test fun whatAKilledProcessLeftIsRemoved() {
        dir.mkdirs(); File(dir, "post-3.pcm.part").writeText("x")
        PieceVoices(dir, Phone(1), heavy).sweep()
        assertFalse(dir.exists() || heavy.isLocked)
    }
}
