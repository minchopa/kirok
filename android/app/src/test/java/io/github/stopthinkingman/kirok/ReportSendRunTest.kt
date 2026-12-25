package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.SendWorld.Reply
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.report.*
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A recording that goes out again by itself has not failed yet, and one that failed in pieces has failed once. */
class ReportSendRunTest {
    @get:Rule val tmp = TemporaryFolder()
    private var n = 0
    private fun world(minutes: Int, provider: MaiProvider = MaiProvider.OPENROUTER, set: SendWorld.() -> Unit = {}) =
        SendWorld(tmp.newFolder("w${n++}"), minutes * 60_000L, provider).apply(set)

    private fun reported(e: EngineException): String? =
        ReportCodes.transcribe(e).let { ReportPolicy.decide(ReportDomain.TRANSCRIBE_MAI, it.code, it.httpStatus, e, ReportModel.MAI_TRANSCRIBE_2_5)?.wire }

    private fun SendWorld.only(): EngineException { assertEquals(RecordingState.NEEDS_ACTION, state); return finals.single() }

    @Test fun whatHelpsItselfIsNoFailure() = runBlocking {
        for (minutes in listOf(5, 46, 90)) for (f in listOf(Reply.Code(520), Reply.Code(408), Reply.Lost, Reply.Code(429), Reply.NoConnection)) {
            val w = world(minutes) { replies += f }
            w.drive()
            assertEquals("$minutes $f", RecordingState.TRANSCRIBED, w.state); assertEquals(emptyList<EngineException>(), w.finals)
        }
        // Between the two tries it waits, and nobody is told anything.
        val waiting = world(5) { replies += Reply.Lost }
        waiting.process()
        assertEquals(RecordingState.RETRYING to AutoSend.LATER_REASON, waiting.state to waiting.reason); assertTrue(waiting.finals.isEmpty())
    }

    @Test fun oneForTheRecordingWhateverItWasSentIn() = runBlocking {
        for (minutes in listOf(5, 46, 90)) for ((f, code) in listOf(Reply.Code(520) to "http_5xx", Reply.Code(408) to "timeout", Reply.Lost to null, Reply.Unreadable to "bad_response")) {
            val w = world(minutes) { otherwise = f }
            w.drive()
            val e = w.only()
            assertEquals("$minutes $f", code, reported(e))
            assertEquals(if (f is Reply.Code) f.code else if (f == Reply.Unreadable) 200 else null, e.code)
            // Two exceptions with one origin: the report names where it began, not where it was put into words.
            assertTrue(e.cause is EngineException || f == Reply.Unreadable)
        }
        // Another piece, after some were done; and the user's own try is another failure.
        val w = world(90) { replies += listOf(Reply.Ok(), Reply.Code(503), Reply.Code(503)) }
        w.drive(); assertEquals("http_5xx", reported(w.only()))
        w.otherwise = Reply.Code(503); w.retry(); w.drive()
        assertEquals(2, w.finals.size)
    }

    /** The process ended before anyone could be told; what is left is the log. */
    @Test fun fromTheLogAlone() = runBlocking {
        val dead = world(5) { step = { if (it == "left") throw Death(it) } }
        dead.drive()
        assertEquals(ReportCode.LOST_RESPONSE, dead.only().reportCode); assertNull("nothing to look into", reported(dead.only()))
        for ((code, azure, want) in listOf(Triple(520, false, "http_5xx"), Triple(408, true, "timeout"), Triple(200, false, "bad_response"))) {
            val w = world(5, if (azure) MaiProvider.AZURE else MaiProvider.OPENROUTER)
            // Killed after the second failure was written down.
            w.otherwise = if (code == 200) Reply.Unreadable else Reply.Code(code)
            var written = 0
            w.step = { if (it == "closed" && ++written == (if (code == 200) 1 else 2)) throw Death(it) }
            w.drive()
            assertEquals("$code", want, reported(w.only())); assertNull(w.only().cause); assertEquals(code, w.only().code)
        }
    }

    /** Turned down, and the process ended before the user could be told; then the settings name another service. */
    @Test fun aRefusalFromTheLogIsThatOfItsService() = runBlocking {
        for ((first, now) in listOf(MaiProvider.OPENROUTER to MaiProvider.OPENROUTER, MaiProvider.OPENROUTER to MaiProvider.AZURE, MaiProvider.AZURE to MaiProvider.OPENROUTER)) {
            val w = world(5, first) { replies += Reply.Code(400); step = { if (it == "closed") throw Death(it) } }
            assertTrue(runCatching { w.process() }.exceptionOrNull() is Death)
            w.step = {}; w.choose(now, held = false); w.drive()
            assertEquals("$first $now", 1, w.sent.size)
            assertEquals("$first $now", if (first == MaiProvider.AZURE) ReportCode.BAD_ENDPOINT else ReportCode.BAD_REQUEST, w.only().reportCode)
            assertEquals("$first $now", if (first == MaiProvider.AZURE) null else "bad_request", reported(w.only()))
        }
        // Nothing went wrong: it stops for the user, who chose another service.
        val other = world(5) { replies += Reply.Lost }
        other.process(); other.choose(MaiProvider.AZURE, held = false); other.drive()
        assertEquals(ReportCode.ENGINE_CHANGED, other.only().reportCode); assertNull(reported(other.only()))
    }

    @Test fun theLogAndThePieces() = runBlocking {
        val broken = world(90) { replies += listOf(Reply.Ok(), Reply.Code(401)) }
        broken.drive(); assertNull("a key", reported(broken.only()))
        File(broken.dir, "sends/1.jsonl").appendText("?\n")
        broken.retry(); broken.drive()
        assertEquals(MaiSplit.UNREADABLE, broken.reason); assertEquals("store", reported(broken.finals.last()))

        val model = world(90) { replies += listOf(Reply.Ok(), Reply.Code(401)) }
        model.drive(); model.model = "mai-transcribe-3"; model.retry(); model.drive()
        assertEquals(MaiSplit.changed(1), model.reason); assertNull("the user's change", reported(model.finals.last()))

        val samples = world(90) { replies += listOf(Reply.Ok(), Reply.Code(401)) }
        samples.drive(); samples.samples -= 320; samples.retry(); samples.drive()
        assertEquals(MaiSplit.changed(1), samples.reason)
        assertEquals("the same file came out differently", "convert_failed", reported(samples.finals.last()))

        val poor = world(5) { budget = 0 }
        poor.drive(); assertNull(reported(poor.only()))
    }

    @Test fun emptyOnlyWhereSomethingWasHeard() = runBlocking {
        for ((quiet, want) in listOf((0..12).toSet() to null, (1..12).toSet() to "empty_audio", emptySet<Int>() to "empty_audio")) {
            val w = world(61) { silent = quiet; otherwise = Reply.Empty }
            w.drive()
            assertEquals(MaiSplit.ALL_EMPTY, w.reason); assertEquals("$quiet", want, reported(w.only()))
        }
    }

    private fun SendWorld.log() = File(dir, "sends/1.jsonl")
    private fun SendWorld.at(step: String, what: () -> Unit) { this.step = { if (it == step) what() } }

    @Test fun aLogThatIsGoneIsNewsWhileTheRecordingIsThere() = runBlocking {
        for ((at, said) in listOf("booked" to MaiSplit.NOT_SENT, "left" to MaiSplit.NOT_SAVED)) {
            val lost = world(5).apply { at(at) { log().delete() } }
            lost.drive()
            assertEquals(said, lost.reason); assertEquals(at, "store", reported(lost.only())); assertEquals(1, lost.finals.size)
            val deleted = world(5).apply { at(at) { log().delete(); row = row.copy(deletedAtMs = now) } }
            runCatching { deleted.process() }
            assertEquals(at, emptyList<EngineException>(), deleted.finals)
        }
        val e = EngineException("m", reportCode = ReportCode.STORE)
        val row = world(5).row
        assertEquals(listOf(true, false, false), listOf(row, row.copy(deletedAtMs = 1), null).map { TranscribeQueue.isFailure(e, it) })
        assertTrue("only for the log", TranscribeQueue.isFailure(EngineException("m", reportCode = ReportCode.HTTP_5XX), null))
    }

    @Test fun aLogThatCannotBeStarted() = runBlocking {
        val noFolder: SendWorld.() -> Unit = { File(dir, "sends").writeText("x") }
        val notWritten: SendWorld.() -> Unit = { File(dir, "sends/1.jsonl.tmp").mkdirs() }
        val notRenamed: SendWorld.() -> Unit = { File(dir, "sends/1.jsonl/x").mkdirs() }
        for ((name, set) in mapOf("folder" to noFolder, "file" to notWritten, "rename" to notRenamed)) {
            val w = world(5, set = set)
            w.drive()
            assertEquals(MaiSplit.NOT_SENT, w.reason); assertEquals(name, "store", reported(w.only())); assertTrue(w.sent.isEmpty())
            assertEquals("once, though tried ${TranscribeQueue.MAX_ATTEMPTS} times", TranscribeQueue.MAX_ATTEMPTS - 1, w.row.attempts)
        }
    }

    /** None of these failures carries the number of a full disk. */
    @Test fun withoutRoomItIsNoFailure() = runBlocking {
        for ((room, want) in listOf(AudioCopy.MIN_FREE_BYTES - 1 to null, AudioCopy.MIN_FREE_BYTES to "store")) {
            val start = world(5) { this.room = room; File(dir, "sends").writeText("x") }
            start.drive(); assertEquals("start $room", want, reported(start.only()))
            val write = world(5) { this.room = room; at("left") { log().delete() } }
            write.drive(); assertEquals("write $room", want, reported(write.only()))
        }
        // The folder is not there yet: the room of the one it will be in counts, not none.
        assertEquals(ReportCode.STORE, SendStore(File(tmp.root, "a/b/c")).reportCode())
    }

    /** One that cannot be read and one that cannot be written are two problems, each with its own cause. */
    @Test fun readingAndWritingTheLogAreToldApart() = runBlocking {
        fun shown(e: EngineException) = ReportSamples.builder().error(ReportDomain.TRANSCRIBE_MAI, ReportCode.STORE, null, e, null)
        val write = world(5).apply { at("left") { log().delete() } }
        write.drive()
        val seen = mutableListOf(shown(write.only()))
        for (text in listOf("", "?\n", "torn")) {
            val w = world(5); w.log().parentFile!!.mkdirs(); w.log().writeText(text)
            w.drive()
            assertEquals(MaiSplit.UNREADABLE, w.reason); assertEquals("store", reported(w.only()))
            assertTrue("$text: ${w.only().cause}", w.only().cause != null)
            seen += shown(w.only())
        }
        assertTrue(seen.drop(1).all { it.exceptions.orEmpty().size > 1 && ReportBuilder.fingerprint(it) != ReportBuilder.fingerprint(seen[0]) })
    }

    /** One that a request does not take is cut; where that is not possible it is a failure of the conversion. */
    @Test fun tooLargeForARequest() = runBlocking {
        val cut = world(46) { replies += Reply.TooLarge }
        cut.drive(); assertTrue(cut.complete && cut.finals.isEmpty())
        val azure = world(46, MaiProvider.AZURE) { replies += Reply.TooLarge }
        azure.drive(); assertEquals("converted_too_large", reported(azure.only()))
    }
}
