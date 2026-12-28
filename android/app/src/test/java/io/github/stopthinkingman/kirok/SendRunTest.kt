package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.SendWorld.Reply
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** How often a recording goes out, in which parts, and what is left of it wherever the app dies. */
class SendRunTest {
    @get:Rule val tmp = TemporaryFolder()
    private var n = 0
    private fun world(minutes: Number, provider: MaiProvider = MaiProvider.OPENROUTER, set: SendWorld.() -> Unit = {}) =
        SendWorld(tmp.newFolder("w${n++}"), (minutes.toDouble() * 60_000).toLong(), provider).apply(set)

    private val hour = 3_600_000L
    private val failures = listOf(Reply.Code(520), Reply.Code(503), Reply.Code(408), Reply.Lost)

    // ---- how many requests

    @Test fun oneThatSucceedsIsSentOnceAndKeepsItsSpeakers() = runBlocking {
        for (w in listOf(world(5), world(46), world(60), world(46, MaiProvider.AZURE), world(90, MaiProvider.AZURE))) {
            w.otherwise = Reply.Ok(speakers = true)
            w.speakers = PieceSpeakers { _, _ -> error("nothing to match") }
            w.drive()
            assertEquals(1, w.sent.size)
            assertTrue(w.whole(0) && w.complete)
            assertEquals(RecordingState.TRANSCRIBED, w.state)
            assertTrue(w.transcript!!.diarized)
            assertEquals(setOf("speaker_1", "speaker_2"), w.transcript!!.speakers.toSet())
            assertTrue(w.sent[0].options.diarize && w.sent[0].options.mayBeEmpty)
            assertEquals("no speakers' note", null, w.transcript!!.diarizeNote)
        }
    }

    @Test fun whereTheLineIs() = runBlocking {
        val ms = 60 * 60_000L
        fun at(d: Long, p: MaiProvider = MaiProvider.OPENROUTER) = SendWorld(tmp.newFolder("b${n++}"), d, p).also { runBlocking { it.drive() } }
        assertEquals(1, at(ms - 1000).sent.size)
        assertEquals(1, at(ms).sent.size)
        assertEquals(13, at(ms + 1000).sent.size)
        assertEquals(1, at(ms + 1000, MaiProvider.AZURE).sent.size)
        at(90 * 60_000L).let { w -> assertEquals(18, w.sent.size); assertEquals(1, w.most()); assertTrue(w.complete) }
        val short = SendWorld(tmp.newFolder("b${n++}"), MaiSplit.WHOLE_MS).apply { replies += Reply.Code(520); runBlocking { drive() } }
        assertEquals(listOf(true, true), short.sent.indices.map(short::whole))
        val longer = SendWorld(tmp.newFolder("b${n++}"), MaiSplit.WHOLE_MS + 1000).apply { replies += Reply.Code(520); runBlocking { drive() } }
        assertEquals("whole, then two pieces", listOf(true, false, false), longer.sent.indices.map(longer::whole))
    }

    @Test fun upToSevenMinutesItGoesWholeTwice() = runBlocking {
        for (provider in MaiProvider.entries) for (f in failures) {
            world(5, provider) { replies += f }.let { w ->
                w.drive()
                assertEquals("$f", listOf(true, true), w.sent.indices.map(w::whole))
                assertEquals(RecordingState.TRANSCRIBED, w.state); assertTrue(w.complete)
                assertEquals("both are in the ledger", 2, w.booked.size)
            }
            world(5, provider) { otherwise = f }.let { w ->
                w.drive()
                assertEquals("$f", 2, w.sent.size)
                assertEquals(RecordingState.NEEDS_ACTION, w.state)
                assertFalse("it would go whole again: nothing else is promised", "나눠" in w.reason)
            }
        }
    }

    @Test fun aLongerOneGoesInPiecesAfterItFailedWhole() = runBlocking {
        for ((provider, minutes) in listOf(MaiProvider.OPENROUTER to 8, MaiProvider.OPENROUTER to 46, MaiProvider.AZURE to 46, MaiProvider.AZURE to 90)) for (f in failures) {
            world(minutes, provider) { replies += f }.let { w ->
                w.drive()
                val pieces = (minutes + 4) / 5
                assertEquals("$provider $minutes $f", 1 + pieces, w.sent.size)
                assertTrue(w.whole(0) && w.sent.drop(1).none { it.fromMs == 0L && it.toMs == w.durationMs })
                assertEquals("every second twice", 2, w.most())
                assertTrue(w.complete)
                assertEquals(RecordingState.TRANSCRIBED, w.state)
                assertTrue("every piece asks for speakers", w.sent.all { it.options.diarize && it.options.mayBeEmpty })
            }
            // The pieces are the one automatic try: one of them failing gets no third.
            for (g in failures) world(minutes, provider) { replies += listOf(f, Reply.Ok(), g) }.let { w ->
                w.drive()
                assertEquals("$provider $minutes $f $g", 3, w.sent.size)
                assertEquals(2, w.most())
                assertEquals(RecordingState.NEEDS_ACTION, w.state)
                val count = (minutes + 4) / 5
                assertTrue(w.reason, "다시 시도하면 끝나지 않은 부분만 보냅니다(${count}개 중 2번째부터)." in w.reason)
                // The user asks for it: only the rest, and with a new count.
                val before = w.sent.size
                w.retry(); w.replies += g; w.drive()
                assertEquals(RecordingState.TRANSCRIBED, w.state)
                assertTrue(w.complete)
                assertEquals("the second twice, the others once", count, w.sent.size - before)
                assertEquals("the first is not sent again", w.sent[2].fromMs, w.sent.drop(before).minOf { it.fromMs })
                assertEquals(2, w.most(before))
            }
        }
    }

    @Test fun overAnHourOnlyTheFailedPieceGoesOnceMore() = runBlocking {
        for (f in failures) {
            world(90) { replies += listOf(Reply.Ok(), f) }.let { w ->
                w.drive()
                assertEquals("$f", 19, w.sent.size)
                assertEquals(w.sent[1].fromMs, w.sent[2].fromMs)
                assertTrue(w.complete)
                assertEquals(19, w.booked.size)
            }
            world(90) { replies += listOf(Reply.Ok(), f, f) }.let { w ->
                w.drive()
                assertEquals("$f", 3, w.sent.size)
                assertEquals(RecordingState.NEEDS_ACTION, w.state)
                w.retry(); w.drive()
                assertEquals("one done, two failed, 17 left", 20, w.sent.size)
                assertTrue(w.complete)
            }
        }
    }

    /** One that is too large for a request has not left, so nothing of it counts yet. */
    @Test fun aFileOverTheLimitGoesInPiecesFromTheStart() = runBlocking {
        world(46) { replies += listOf(Reply.TooLarge, Reply.Code(520)) }.let { w ->
            w.drive()
            assertEquals("ten pieces, the first twice", 11, w.sent.size)
            assertTrue(w.complete)
            assertEquals(2, w.most())
        }
        for (w in listOf(world(46, MaiProvider.AZURE), world(6))) {
            w.replies += Reply.TooLarge
            w.drive()
            assertEquals(0, w.sent.size)
            assertEquals(RecordingState.NEEDS_ACTION to "변환된 파일이 25MB 한도를 벗어납니다. Gemini를 선택해 주세요.", w.state to w.reason)
            assertEquals("nothing was booked", emptyList<Any>(), w.costs.rows)
        }
    }

    // ---- what never goes out again by itself

    @Test fun refusalsAndUnreadableAnswersStop() = runBlocking {
        for (minutes in listOf(5, 46, 90)) for (r in listOf(Reply.Unreadable, Reply.Code(400), Reply.Code(401), Reply.Code(402), Reply.Code(413), Reply.Code(422))) {
            val w = world(minutes) { replies += r }
            w.drive()
            assertEquals("$minutes $r", 1, w.sent.size)
            assertEquals(RecordingState.NEEDS_ACTION, w.state)
            assertEquals("$r", if (r == Reply.Unreadable) 1 else 0, w.booked.size)
            assertEquals("a refusal is not a failure of the whole", minutes == 46 && r == Reply.Unreadable, MaiSplit.IN_PIECES_NEXT in w.reason)
            w.retry(); w.drive()
            assertTrue(w.complete)
            assertEquals("$minutes $r", minutes != 90 && !(minutes == 46 && r == Reply.Unreadable), w.whole(1))
        }
    }

    private val targets = listOf<SendWorld.(Boolean) -> Unit>({ choose(MaiProvider.AZURE, held = it) }, { choose(e = SttEngineId.GEMINI, held = it) })
    private fun SendWorld.once(at: String, sends: Int, then: SendWorld.() -> Unit) {
        var done = false
        val before = step
        step = { before(it); if (!done && it == at && sent.size == sends) { done = true; then() } }
    }

    private fun assertStopped(what: String, w: SendWorld, sends: Int) {
        assertEquals("$what: requests", sends, w.sent.size)
        assertTrue("$what: all to the first", w.sent.all { it.to == MaiProvider.OPENROUTER }); assertEquals("$what: elsewhere", 0, w.elsewhere)
        assertEquals(what, RecordingState.NEEDS_ACTION to TranscribeQueue.ENGINE_CHANGED, w.state to w.reason)
    }

    /** It was sent to one service; to another it goes only when the user says so. */
    @Test fun whatWasSentStaysWithItsServiceUntilTheUserSaysSo() = runBlocking {
        for (minutes in listOf(5, 46, 90)) for ((n, change) in targets.withIndex()) {
            for (r in listOf(Reply.Code(408), Reply.Lost, Reply.Code(520), Reply.Code(503))) {
                val w = world(minutes) { replies += r; once("left", 1) { change(true) } }
                w.drive()
                assertStopped("$minutes $n $r", w, 1)
                assertEquals("what it may have cost stays", listOf(w.booked.single().costMicros), w.costs.rows.map { it.costMicros })
                assertTrue(w.booked.single().costMicros > 0)
                w.retry(); w.drive()
                assertEquals("$minutes $n $r ${w.reason} ${w.sent.map { it.to }}", RecordingState.TRANSCRIBED, w.state)
                if (n == 0) { assertTrue(w.sent.drop(1).all { it.to == MaiProvider.AZURE }); assertTrue(w.complete) } else assertEquals(1, w.elsewhere)
            }
            // Killed with the request out; and the settings changed by something that holds nothing, during the wait.
            val killed = world(minutes) { once("left", 1) { change(true); throw Death("left") } }
            killed.drive()
            assertStopped("$minutes $n killed", killed, 1)
            assertEquals(1, killed.booked.size); assertTrue(killed.booked.single().costMicros > 0)
            val waits = world(minutes) { replies += Reply.Lost }
            waits.process(); assertEquals(AutoSend.LATER_REASON, waits.reason)
            waits.change(false); waits.drive()
            assertStopped("$minutes $n waits", waits, 1)
        }
    }

    /**
     * Where a recording of 90 minutes (18 pieces) goes, and how often, by what is written of it, what the settings name and
     * what happens ("last": only the last piece has words). OpenRouter, Azure (whole at first), another engine; "!": it stops and says why.
     */
    @Test fun whereItGoesFromEveryState() = runBlocking {
        val table = """
            nothing auto    | 18 0 0  | 0 1 0   | 0 0 1
            nothing retry   | 18 0 0  | 0 1 0   | 0 0 1
            refused auto    | 0 0 0 ! | 0 0 0 ! | 0 0 0 !
            refused retry   | 18 0 0  | 0 18 0  | 0 0 1
            refused restart | 18 0 0  | 0 18 0  | 0 0 1
            partly  auto    | 15 0 0  | 0 0 0 ! | 0 0 0 !
            partly  retry   | 15 0 0  | 0 15 0  | 0 0 1
            partly  restart | 18 0 0  | 0 18 0  | 0 0 1
            all     auto    | 0 0 0   | 0 0 0   | 0 0 0
            all     retry   | 0 0 0   | 0 0 0   | 0 0 0
            all     restart | 18 0 0  | 0 18 0  | 0 0 1
            last    auto    | 0 0 0   | 0 0 0   | 0 0 0
            last    retry   | 0 0 0   | 0 0 0   | 0 0 0
            last    restart | 18 0 0  | 0 18 0  | 0 0 1
            empty   auto    | 0 0 0   | 0 0 0   | 0 0 0
            empty   retry   | 0 0 0   | 0 0 0   | 0 0 1
            empty   restart | 18 0 0  | 0 18 0  | 0 0 1
        """.trimIndent().lines()
        val wrong = mutableListOf<String>()
        for (line in table) for ((n, cell) in line.split("|").drop(1).withIndex()) {
            val (state, action) = line.substringBefore("|").trim().split(Regex(" +"))
            val w = world(90)
            val sends = when (state) { "nothing" -> 0; "refused" -> 1; "partly" -> 3; else -> 18 }
            if (state == "refused") w.replies += Reply.Code(400)
            if (state == "empty") w.otherwise = Reply.Empty
            if (state == "last") repeat(17) { w.replies += Reply.Empty }
            if (sends > 0) {
                // The books are done, the transcript is not saved.
                w.once("closed", sends) { throw Death("closed") }
                assertTrue(runCatching { w.process() }.exceptionOrNull() is Death)
            }
            w.otherwise = Reply.Ok()
            fun books() = w.booked.map { it.interactionId to it.costMicros }
            val before = books()
            // The settings hold what waits; only a restored backup changes them without that.
            if (action != "auto") { w.choose(e = SttEngineId.GEMINI); w.choose(); assertEquals(TranscribeQueue.ENGINE_CHANGED, w.reason) }
            when (n) { 1 -> w.choose(MaiProvider.AZURE, held = false); 2 -> w.choose(e = SttEngineId.GEMINI, held = false) }
            if (action == "restart") { assertTrue(w.store.canRestart(1)); w.store.restart(1) }
            if (action != "auto") w.retry()
            w.drive()
            val now = w.sent.drop(sends)
            val got = "${now.count { it.to == MaiProvider.OPENROUTER }} ${now.count { it.to == MaiProvider.AZURE }} ${w.elsewhere}" + if (w.state == RecordingState.NEEDS_ACTION) " !" else ""
            val what = "$state $action $n"
            if (got != cell.trim()) { wrong += "$what: $got instead of ${cell.trim()}"; continue }
            if (now.isEmpty()) assertEquals("$what: the books", before, books())
            if (w.elsewhere == 0 && w.state == RecordingState.TRANSCRIBED && (state != "last" || now.isNotEmpty())) assertTrue(what, w.complete)
            if (state == "empty" && got == "0 0 0") assertEquals(what, RecordingState.SKIPPED to TranscribeQueue.NO_SPEECH, w.state to w.reason)
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test fun betweenThePiecesToo() = runBlocking {
        for ((n, change) in targets.withIndex()) {
            for (kill in listOf(false, true)) {
                val w = world(90) { once("left", 3) { change(true); if (kill) throw Death("left") } }
                w.drive()
                assertStopped("$n $kill", w, 3)
                assertEquals(3, w.booked.size)
            }
            // Cut after it went whole; dies with the new plan written and nothing of it sent.
            val cut = world(46) { replies += Reply.Code(520) }
            var planned = false
            cut.step = { if (it == "plan") planned = true; if (planned && it == "claimed") { cut.step = {}; throw Death(it) } }
            assertTrue(runCatching { cut.process() }.exceptionOrNull() is Death)
            cut.change(false); cut.drive()
            assertStopped("$n cut", cut, 1)
        }
    }

    @Test fun changedAndChangedBackItGoesOn() = runBlocking {
        for ((_, change) in targets.withIndex()) for (r in listOf(Reply.Code(408), Reply.Code(520), Reply.Lost)) {
            val w = world(46) { replies += r; once("left", 1) { change(true); choose(MaiProvider.OPENROUTER) } }
            w.drive()
            assertEquals(RecordingState.TRANSCRIBED, w.state); assertTrue(w.complete)
            assertTrue(w.sent.all { it.to == MaiProvider.OPENROUTER }); assertEquals(11, w.sent.size); assertEquals(0, w.elsewhere)
        }
    }

    /** Paid for in full: it ends with what came back, whatever the settings say by now. */
    @Test fun whenAllCameBackAChangeStopsNothing() = runBlocking {
        for ((minutes, sends) in listOf(5 to 1, 90 to 18)) for ((n, change) in targets.withIndex()) for (at in listOf("written", "closed", "none")) {
            val w = world(minutes) { once("left", sends) { change(true) }; if (at != "none") once(at, sends) { throw Death(at) } }
            w.drive()
            assertEquals("$minutes $n $at", RecordingState.TRANSCRIBED, w.state)
            assertTrue("$minutes $n $at", w.complete); assertEquals(sends, w.sent.size); assertEquals(0, w.elsewhere)
        }
    }

    /** The refusal is in the file; the app dies before the row says so. Asking again would be refused again, or cost something. */
    @Test fun aRefusalStaysOneWhereverItDies() = runBlocking {
        for (minutes in listOf(5, 46, 90)) for (code in listOf(400, 401, 402, 403, 413, 422)) for (at in listOf("written", "closed")) for (terms in listOf(false, true)) {
            val what = "$minutes $code $at $terms"
            val w = world(minutes) { replies += Reply.Code(code); once(at, 1) { if (terms) this.terms = listOf("다른 말"); throw Death(at) } }
            w.drive()
            assertEquals(what, 1, w.sent.size)
            assertEquals(what, RecordingState.NEEDS_ACTION, w.state); assertTrue(w.reason, "($code)" in w.reason)
            assertEquals("$what: nothing is booked", emptyList<Any>(), w.costs.rows)
            w.retry(); w.drive()
            assertEquals(what, RecordingState.TRANSCRIBED, w.state); assertTrue(what, w.complete)
        }
        // For now only: it goes again as before.
        val busy = world(5) { replies += Reply.Code(429); once("written", 1) { throw Death("written") } }
        busy.drive()
        assertEquals(RecordingState.TRANSCRIBED, busy.state); assertEquals(2, busy.sent.size)
        // Without anything to hear it is an empty result, dead or not.
        for (code in listOf(400, 422)) for (at in listOf("written", "closed")) {
            val w = world(90) { silent = setOf(0); replies += Reply.Code(code); once(at, 1) { throw Death(at) } }
            w.drive()
            assertEquals(RecordingState.TRANSCRIBED, w.state); assertEquals(18, w.sent.size)
        }
    }

    @Test fun aWordKeepsToItsPiece() {
        fun part(from: Long, to: Long, vararg at: Pair<Long, Long>) = SplitJoin.Part(from, to, true, "", at.map { (a, b) -> TranscriptWord("w$from-$a", a, b, "s") })
        val parts = listOf(part(0, 10_000, 100L to 500L, 9_800L to 10_700L, 10_900L to 11_400L), part(10_000, 20_000, -50L to 200L, 50L to 400L))
        val t = SplitJoin.join(parts, null, "m", 0)!!
        assertEquals("none is left out", parts.flatMap { p -> p.words.map { it.text } }, t.words.map { it.text })
        assertEquals(listOf(100L to 500L, 9_800L to 10_000L, 10_000L to 10_000L, 10_000L to 10_200L, 10_050L to 10_400L), t.words.map { it.startMs to it.endMs })
        assertEquals("in order", t.words.map { it.startMs }.sorted(), t.words.map { it.startMs })
    }

    @Test fun theBudgetIsAskedBeforeTheSecondTry() = runBlocking {
        for ((minutes, room) in listOf(5 to 1.5, 46 to 1.5)) {
            val w = world(minutes) { replies += Reply.Code(520); budget = (minutes * rate * room).toLong() }
            w.drive()
            assertEquals(1, w.sent.size)
            assertEquals(RecordingState.NEEDS_ACTION, w.state)
            assertTrue(w.reason, "예산" in w.reason)
            assertEquals("the first stays, the second is given back", listOf(true), w.costs.rows.map { it.interactionId != null })
        }
    }

    @Test fun onlyWhatIsLeftIsBooked() = runBlocking {
        val w = world(90) { replies += listOf(Reply.Ok(), Reply.Ok(), Reply.Unreadable) }
        w.drive()
        w.retry(); w.turns.clear()
        w.drive()
        assertEquals(80 * 60_000L, w.turns.first())
        assertEquals(5 * 60_000L, w.turns.last())
        assertEquals(19, w.booked.size)
        assertEquals("actual for those that came back, the estimate for the one unread", 18 * (5 * w.rate / 2) + 5 * w.rate, w.booked.sumOf { it.costMicros })
        assertEquals("no reservation is left", 19, w.costs.rows.size)
    }

    @Test fun refusedForNowIsTriedForTwoDaysAndNotCounted() = runBlocking {
        for (r in listOf(Reply.Code(429), Reply.NoConnection)) {
            val w = world(5) { replies += listOf(r, r, r, Reply.Code(520), r) }
            w.drive()
            assertEquals("$r", RecordingState.TRANSCRIBED, w.state)
            assertEquals("the 520 and what worked", 2, w.booked.size)
            val never = world(46) { otherwise = r }
            val from = never.now
            never.drive()
            assertEquals(RecordingState.NEEDS_ACTION, never.state)
            assertTrue("${never.now - from}", never.now - from in 48 * hour..49 * hour)
            assertEquals(emptyList<Any>(), never.costs.rows)
            never.otherwise = Reply.Ok(); never.sent.clear(); never.retry(); never.drive()
            assertEquals("still whole", 1, never.sent.size)
        }
    }

    /** The tries that cost nothing are counted for each piece, not for the recording. */
    @Test fun aFinishedPieceSetsTheTriesBack() = runBlocking {
        val most = TranscribeQueue.MAX_ATTEMPTS - 1
        for (r in listOf(Reply.Code(429), Reply.NoConnection)) {
            for (each in listOf(1, most)) {
                val w = world(120) { repeat(24) { repeat(each) { replies += r }; replies += Reply.Ok() } }
                w.drive()
                assertEquals("$r $each", RecordingState.TRANSCRIBED, w.state)
                assertTrue(w.complete); assertEquals(24, w.booked.size)
            }
            val stuck = world(120) { repeat(4) { replies += r; replies += Reply.Ok() }; otherwise = r }
            stuck.drive()
            assertEquals("$r", RecordingState.NEEDS_ACTION, stuck.state)
            assertEquals(4, stuck.booked.size)
            // Not by a request that may have been paid for: the piece is not finished with it.
            val unsure = world(5) { repeat(most) { replies += r }; replies += Reply.Code(520); otherwise = r }
            val from = unsure.now
            unsure.drive()
            assertEquals("$r", RecordingState.NEEDS_ACTION, unsure.state)
            assertEquals(1, unsure.booked.size)
            assertTrue(unsure.now - from in 48 * hour..49 * hour)
        }
        // Killed between the answer in the file and the row: the next run closes the request, and sets them back too.
        val w = world(120) { repeat(3) { replies += Reply.Code(429) }; replies += Reply.Ok(); repeat(most) { replies += Reply.Code(429) } }
        var died = false
        w.step = { if (it == "written" && w.sent.size == 4 && !died) { died = true; throw Death(it) } }
        w.drive()
        assertTrue(died); assertEquals(RecordingState.TRANSCRIBED, w.state); assertTrue(w.complete)
        // One without anything to hear that the server refuses is finished as well.
        val silent = world(120) { silent = setOf(0); repeat(3) { replies += Reply.Code(429) }; replies += Reply.Code(400); repeat(most) { replies += Reply.Code(429) } }
        silent.drive()
        assertEquals(RecordingState.TRANSCRIBED, silent.state)
    }

    @Test fun aStoppedWorkerIsNotAFailure() = runBlocking {
        val w = world(46)
        w.step = { if (it == "left" && w.sent.size == 1) throw CancellationException("stopped") }
        assertTrue(runCatching { w.process() }.exceptionOrNull() is CancellationException)
        w.step = {}
        assertEquals("the row still names the request", true, w.row.interactionId?.startsWith(EngineRef.RECORDED))
        w.drive()
        assertEquals(2, w.most()); assertTrue(w.complete)
    }

    @Test fun aDeletedRecordingIsLeftAlone() = runBlocking {
        val w = world(90)
        w.step = { if (it == "closed" && w.sent.size == 3) w.row = w.row.copy(deletedAtMs = 5) }
        w.process()
        assertEquals(3, w.sent.size)
        w.process()
        assertEquals(3, w.sent.size)
    }

    /** Sent by a version without this log: nothing is known of it, so the user is asked, as before. */
    @Test fun aRequestOfAnEarlierVersionIsNotSentAgain() = runBlocking {
        for (row in listOf<(io.github.stopthinkingman.kirok.data.db.RecordingEntity) -> io.github.stopthinkingman.kirok.data.db.RecordingEntity>(
            { it.copy(state = RecordingState.TRANSCRIBING, interactionId = "mai:0b7a") },
            { it.copy(state = RecordingState.TRANSCRIBING) },
            { it.copy(state = RecordingState.TRANSCRIBING, interactionId = "mai:r:its-log-is-gone") },
        )) {
            val w = world(46); w.row = row(w.row)
            w.drive()
            assertEquals(0, w.sent.size)
            assertEquals(RecordingState.NEEDS_ACTION to TranscribeQueue.LOST_RESPONSE, w.state to w.reason)
        }
        val stopped = world(46); stopped.row = stopped.row.copy(state = RecordingState.NEEDS_ACTION, stateReason = "MAI 서버 오류 (520). …")
        stopped.drive()
        assertEquals("one that had stopped stays stopped", 0, stopped.sent.size)
    }

    // ---- when

    @Test fun soonAfterA5xxAndFiveMinutesAfterSilence() = runBlocking {
        world(5) { replies += Reply.Code(503) }.let { w ->
            w.process()
            assertEquals(listOf(AutoSend.SOON_MS), w.pauses)
            assertEquals(RecordingState.TRANSCRIBED, w.state)
        }
        for (f in listOf(Reply.Code(408), Reply.Lost)) for (minutes in listOf(5, 46, 90)) {
            val w = world(minutes) { replies += f }
            w.process()
            assertEquals(1, w.sent.size)
            assertEquals(RecordingState.RETRYING to AutoSend.LATER_REASON, w.state to w.reason)
            assertEquals("no attempt of the other count", 0, w.row.attempts)
            assertFalse(TranscribeQueue.isDue(w.row, w.now + AutoSend.LATER_MS - 1))
            assertTrue(TranscribeQueue.isDue(w.row, w.now + AutoSend.LATER_MS))
            assertEquals(AutoSend.LATER_MS, TranscribeQueue.nextRetryDelayMs(listOf(w.row), w.now))
            // Others go on meanwhile.
            val other = w.row.copy(id = 2, state = RecordingState.QUEUED, stateReason = null)
            assertEquals(2L, TranscribeQueue.next(listOf(w.row, other), emptySet(), w.now)?.id)
            // Killed and started in between, or woken for another reason: neither sooner nor more often.
            repeat(3) { w.now += 60_000; w.process(); assertEquals(1, w.sent.size) }
            w.now += 2 * 60_000 + 1
            w.process()
            assertEquals(RecordingState.TRANSCRIBED, w.state)
            assertTrue(w.sent[1].atMs - w.sent[0].atMs >= AutoSend.LATER_MS)
            assertEquals(2, w.most())
        }
    }

    @Test fun aClockSetBackDoesNotMakeItWaitForLong() = runBlocking {
        val w = world(5) { replies += Reply.Lost }
        w.process(); w.now -= 86_400_000
        w.process()
        assertEquals(2, w.sent.size)
    }

    // ---- the app dies

    private val points = listOf("claimed", "submitting", "booked", "recorded", "left", "written", "closed", "plan", "paused", "joined", "saved")

    /** At every step, at every occurrence of it, and at every pair of steps, with failures on the way. */
    @Test fun whereverItDiesNothingGoesOutThreeTimes() = runBlocking {
        for ((minutes, script) in listOf(5 to emptyList<Reply>(), 8 to emptyList(), 8 to listOf(Reply.Code(520)), 8 to listOf(Reply.Lost), 61 to emptyList(), 61 to listOf(Reply.Ok(), Reply.Code(520)))) {
            // Every step of a run without a death, by its number.
            var steps = 0
            world(minutes) { replies += script; step = { steps++ } }.drive()
            val firsts = if (minutes == 61) (0 until steps step 3) else (0 until steps)
            for (first in firsts) for (second in listOf(null, 0, 1, 2, 3, 4, 5, 6, 7)) {
                var i = 0
                var next = first
                var deaths = 0
                val w = world(minutes) { replies += script }
                w.step = { at -> assertTrue(at, at in points); if (i++ == next) { deaths++; next = if (deaths == 1 && second != null) i + second else -1; throw Death(at) } }
                w.drive()
                val what = "$minutes $script $first $second: ${w.sent.size} ${w.state} ${w.reason}"
                assertTrue(what, w.most() <= AutoSend.MAX)
                assertTrue(what, w.state == RecordingState.TRANSCRIBED || w.state == RecordingState.NEEDS_ACTION)
                assertEquals("$what: each request that left is booked, and nothing else", true, w.booked.size >= w.sent.size && w.costs.rows.size == w.booked.size)
                if (w.state == RecordingState.NEEDS_ACTION) {
                    // The user's try: nothing that has come back goes out again.
                    val before = w.sent.size
                    w.step = {}; w.replies.clear(); w.retry(); w.drive()
                    assertEquals(what, 1, w.most(before))
                }
                assertEquals(what, RecordingState.TRANSCRIBED, w.state)
                assertTrue(what, w.complete)
                assertEquals("the log is gone, or the next start sweeps it", true, w.store.ids().isEmpty() || deaths > 0)
            }
        }
    }

    @Test fun anAnswerOnTheDiskIsNeverPaidForTwice() = runBlocking {
        for (minutes in listOf(5, 90)) for (at in listOf("written", "closed", "joined")) {
            val w = world(minutes)
            var dead = false
            w.step = { if (it == at && !dead && w.sent.size == (if (minutes == 5) 1 else 18)) { dead = true; throw Death(it) } }
            runCatching { w.process() }.exceptionOrNull().let { assertTrue(it is Death) }
            w.turns.clear()
            w.budget = 0
            w.drive()
            assertEquals("$minutes $at", RecordingState.TRANSCRIBED, w.state)
            assertEquals(1, w.most())
            assertEquals("nothing left to send: neither budget nor network is asked", emptyList<Long>(), w.turns)
        }
    }

    /** Killed again and again right after sending, without the user doing anything. */
    @Test fun noNumberOfRestartsRaisesTheCount() = runBlocking {
        for (minutes in listOf(5, 46, 90)) {
            val w = world(minutes)
            w.step = { if (it == "left") throw Death(it) }
            w.drive()
            assertEquals(2, w.sent.size); assertEquals(RecordingState.NEEDS_ACTION, w.state)
            assertTrue(w.reason, w.reason.startsWith("MAI의 응답을 받지 못했습니다."))
            repeat(5) { w.drive() }
            assertEquals(2, w.sent.size)
        }
    }

    // ---- pieces without sound

    @Test fun aPieceWithoutSoundMayBeEmpty() = runBlocking {
        for (r in listOf(Reply.Empty, Reply.Code(400), Reply.Code(422))) {
            val w = world(61) { silent = setOf(1, 2); replies += listOf(Reply.Ok(), r, r) }
            w.drive()
            assertEquals("$r", RecordingState.TRANSCRIBED, w.state)
            assertEquals(13, w.sent.size)
            val note = w.transcript!!.words.single { SplitJoin.isNote(it.text) }
            assertEquals("[4:41~14:04 소리가 거의 없어 전사할 내용이 없었습니다]", note.text)
            assertTrue(note.text in w.transcript!!.text)
            assertEquals("a refusal costs nothing", if (r == Reply.Empty) 13 else 11, w.booked.size)
            assertTrue(w.transcript!!.words.map { it.startMs }.let { it == it.sorted() })
        }
    }

    @Test fun aPieceWithSoundThatIsRefusedFails() = runBlocking {
        for (code in listOf(400, 422)) {
            val w = world(61) { silent = setOf(2); replies += listOf(Reply.Ok(), Reply.Code(code)) }
            w.drive()
            assertEquals(RecordingState.NEEDS_ACTION, w.state)
            assertEquals(2, w.sent.size)
            assertTrue(w.reason, "거절했습니다 ($code)" in w.reason)
        }
        // Empty with sound in it: taken, and said.
        val w = world(61) { replies += listOf(Reply.Ok(), Reply.Empty) }
        w.drive()
        assertEquals("[4:41~9:23 소리가 있지만 전사 결과가 비었습니다]", w.transcript!!.words.single { SplitJoin.isNote(it.text) }.text)
    }

    @Test fun allEmptyEndsWithoutATranscript() = runBlocking {
        for (minutes in listOf(5, 61)) for (quiet in listOf(true, false)) {
            val w = world(minutes) { if (quiet) silent = (0..12).toSet(); otherwise = Reply.Empty }
            w.drive()
            assertEquals(RecordingState.SKIPPED to "말소리 없음", w.state to w.reason)
            assertEquals(null, w.transcript)
            assertEquals("the log is gone", emptySet<Long>(), w.store.ids())
            assertEquals("what it cost stays", w.sent.size, w.booked.size)
        }
    }

    // ---- the log and what it was made for

    @Test fun termsStayThoseOfTheStart() = runBlocking {
        val w = world(90) { replies += listOf(Reply.Ok(), Reply.Code(401)) }
        w.drive()
        w.terms = listOf("다른 말"); w.retry(); w.drive()
        assertEquals("no piece again", 19, w.sent.size)
        assertEquals(setOf(listOf("키록")), w.sent.map { it.options.customVocabulary }.toSet())
        // Refused at once, for a term perhaps: the next try takes the new ones.
        val refused = world(5) { replies += Reply.Code(400) }
        refused.drive(); refused.terms = listOf("새 말"); refused.retry(); refused.drive()
        assertEquals(listOf(listOf("키록"), listOf("새 말")), refused.sent.map { it.options.customVocabulary })
    }

    @Test fun anotherModelOrRecordingAsksBeforeItStartsOver() = runBlocking {
        for (change in listOf<SendWorld.() -> Unit>({ model = "mai-transcribe-3" }, { bytes++ })) {
            val w = world(90) { replies += listOf(Reply.Ok(), Reply.Ok(), Reply.Code(401)) }
            w.drive(); w.change(); w.retry(); w.drive()
            assertEquals(3, w.sent.size)
            assertEquals(RecordingState.NEEDS_ACTION to MaiSplit.changed(2), w.state to w.reason)
            assertTrue(w.store.canRestart(1))
            w.store.restart(1); w.retry(); w.drive()
            assertEquals(3 + 18, w.sent.size); assertTrue(w.complete)
            // Nothing done yet: nothing is lost by cutting anew, but the count stays.
            val none = world(90) { replies += listOf(Reply.Lost) }
            none.process(); none.change(); none.replies += Reply.Lost; none.now += AutoSend.LATER_MS; none.drive()
            assertEquals(2, none.sent.size); assertEquals(2, none.most())
        }
        // The same size and length, other samples: found when the pieces have to be made again.
        val w = world(90) { replies += listOf(Reply.Ok(), Reply.Code(401)) }
        w.drive(); w.samples -= 320; w.retry(); w.drive()
        assertEquals(MaiSplit.changed(1), w.reason)
        assertEquals(2, w.sent.size)
    }

    @Test fun aLogThatCannotBeReadAsksToo() = runBlocking {
        val w = world(90) { replies += listOf(Reply.Ok(), Reply.Code(401)) }
        w.drive()
        val f = File(w.dir, "sends/1.jsonl")
        val good = f.readText()
        f.writeText(good.replaceFirst("\"kind\":\"DONE\"", "\"kind\":\"WHAT\""))
        w.retry(); w.drive()
        assertEquals(RecordingState.NEEDS_ACTION to MaiSplit.UNREADABLE, w.state to w.reason)
        assertEquals(2, w.sent.size)
        assertTrue(w.store.canRestart(1))
        // A line that was being written when the power went: it had not led to anything yet.
        f.writeText(good + "{\"kind\":\"SEND\",\"pie")
        w.retry(); w.drive()
        assertTrue(w.complete); assertEquals(1 + 1 + 17, w.sent.size)
    }

    /** However much of the end of the log is missing: an answer that is still in it is not paid for again, and it comes to an end. */
    @Test fun aLogCutOffAnywhere() = runBlocking {
        val length = world(8) { replies += listOf(Reply.Code(520), Reply.Ok(), Reply.Code(520)) }.let { it.drive(); File(it.dir, "sends/1.jsonl").readBytes() }
        val lines = length.indices.filter { length[it] == '\n'.code.toByte() }
        for (cut in (lines.flatMap { listOf(it, it + 1, it + 2) } + (0..length.size step 211)).filter { it <= length.size }.distinct()) for (tried in listOf(true, false)) {
            val w = world(8) { replies += listOf(Reply.Code(520), Reply.Ok(), Reply.Code(520)) }
            w.drive()
            assertEquals(3, w.sent.size)
            val f = File(w.dir, "sends/1.jsonl")
            f.writeBytes(f.readBytes().copyOf(cut))
            val done = f.readText().substringBeforeLast('\n', "").contains("\"DONE\"")
            // The user's try, or the queue finding the row as it was before the last state was saved.
            if (tried) w.retry() else w.row = w.row.copy(state = RecordingState.QUEUED)
            w.drive()
            val what = "$cut of ${length.size} $tried ${w.state} ${w.reason}"
            if (cut <= lines[0]) assertEquals(what, listOf(3, MaiSplit.UNREADABLE), listOf(w.sent.size, w.reason))
            else {
                assertTrue(what, w.state == RecordingState.TRANSCRIBED && w.complete || w.state == RecordingState.NEEDS_ACTION)
                if (done) assertEquals(what, 1, w.sent.count { it.fromMs == 0L && !(it.toMs == w.durationMs) })
                assertTrue(what, w.most(3) <= AutoSend.MAX)
            }
        }
    }

    /** The length in the list is what the phone says; the sound may be another. */
    @Test fun aRecordingShorterThanItSays() = runBlocking {
        for (seconds in listOf(1, 60, 8 * 60)) {
            val w = world(90) { samples = seconds * 16_000L }
            w.drive()
            assertEquals("$seconds", if (seconds > 300) 2 else 1, w.sent.size)
            assertEquals(RecordingState.TRANSCRIBED, w.state)
        }
    }

    @Test fun whatCannotBeWrittenDownIsNotSent() = runBlocking {
        val w = world(90)
        w.step = { if (it == "booked" && w.sent.size == 1) File(w.dir, "sends/1.jsonl").delete() }
        w.drive()
        assertEquals(1, w.sent.size)
        assertEquals(RecordingState.NEEDS_ACTION to MaiSplit.NOT_SENT, w.state to w.reason)
        assertFalse("nothing was sent", "청구됐을" in w.reason)
        assertEquals("what did not leave is not booked", 1, w.booked.size)
        val answer = world(5)
        answer.step = { if (it == "left") File(answer.dir, "sends/1.jsonl").delete() }
        answer.drive()
        assertEquals(1, answer.sent.size); assertEquals(MaiSplit.NOT_SAVED, answer.reason); assertEquals(1, answer.booked.size)
        val full = world(5)
        File(full.dir, "sends").writeText("no folder can be made here")
        full.drive()
        assertEquals("not even begun", 0, full.sent.size)
        assertEquals(RecordingState.NEEDS_ACTION to MaiSplit.NOT_SENT, full.state to full.reason)
        assertEquals(0, full.booked.size)
    }

    // ---- speakers of the pieces

    private fun matched(p: List<SpeakerPiece>) = p.map { piece -> piece.words.map { w: TranscriptWord -> w.speaker?.let { "person-$it" } } }

    @Test fun theMatcherGetsEveryPieceOnceAndItsAnswerIsUsed() = runBlocking {
        val w = world(61) { otherwise = Reply.Ok(speakers = true) }
        var calls = 0
        w.speakers = PieceSpeakers { id, p ->
            calls++
            assertEquals(1L, id); assertEquals(13, p.size); assertEquals(0L, p[0].startMs); assertEquals(w.durationMs, p.last().endMs)
            assertTrue("times within the piece", p.all { it.words.first().startMs < 1000 && it.words.all { x -> x.endMs <= it.endMs - it.startMs + 400 } })
            matched(p)
        }
        w.drive()
        assertEquals(1, calls)
        assertTrue(w.transcript!!.diarized && w.complete)
        assertEquals(setOf("person-speaker_1", "person-speaker_2"), w.transcript!!.speakers.toSet())
        assertNull(w.transcript!!.diarizeNote)
    }

    @Test fun withoutAMatchThereAreNoSpeakersAndNoWait() = runBlocking {
        val ways = mapOf(
            "not possible" to PieceSpeakers.NONE,
            "fails" to PieceSpeakers { _, _ -> error("no") },
            "too large" to PieceSpeakers { _, _ -> throw OutOfMemoryError() },
            "library" to PieceSpeakers { _, _ -> throw UnsatisfiedLinkError() },
            "gives itself up" to PieceSpeakers { _, _ -> throw CancellationException() },
            "never ends" to PieceSpeakers { _, _ -> awaitCancellation() },
            "does not listen" to PieceSpeakers { _, _ -> Thread.sleep(3_000); null },
            "does not fit" to PieceSpeakers { _, p -> matched(p).dropLast(1) },
            "does not fit the words" to PieceSpeakers { _, p -> matched(p).map { it.drop(1) } },
        )
        for ((name, m) in ways) {
            val w = world(61) { otherwise = Reply.Ok(speakers = true); speakers = m; matchMs = 100 }
            val start = System.nanoTime()
            w.drive()
            assertTrue(name, System.nanoTime() - start < 2_500_000_000)
            assertEquals(name, RecordingState.TRANSCRIBED, w.state)
            assertEquals(name, 13, w.sent.size)
            assertTrue(name, w.complete && !w.transcript!!.diarized && w.transcript!!.words.none { it.speaker != null })
            assertEquals(name, MaiSplit.NOT_MATCHED, w.transcript!!.diarizeNote)
            assertTrue("the phone may look for them afterwards", io.github.stopthinkingman.kirok.network.stt.ondevice.PostDiarizer.eligible(w.transcript!!))
        }
    }

    /** As the recording is long: two minutes for 46, no less, and no more than for two hours. */
    @Test fun howLongMatchingMayTake() = runBlocking {
        val m = 60_000L
        assertEquals(listOf(120_000L, 120_000L, 120_000L), listOf(0L, 8 * m, 46 * m - 1).map(PieceSpeakers::limitMs))
        assertEquals(120_000L, PieceSpeakers.limitMs(46 * m))
        assertEquals("a second more", 120_043L, PieceSpeakers.limitMs(46 * m + 1000))
        assertEquals(156_521L, PieceSpeakers.limitMs(60 * m))
        assertEquals(234_782L, PieceSpeakers.limitMs(90 * m))
        assertEquals(313_043L, PieceSpeakers.limitMs(120 * m))
        assertEquals(listOf(313_043L, 313_043L), listOf(120 * m + 1, 600 * m).map(PieceSpeakers::limitMs))
        val w = world(90) { otherwise = Reply.Ok(speakers = true); speakers = PieceSpeakers { _, p -> matched(p) } }
        w.drive()
        assertEquals("by the whole recording", listOf(90 * m), w.matching)
    }

    /** The system stops a worker that runs too long; the process goes on. */
    @Test fun aWorkerStoppedWhileMatchingSendsNothingAgain() = runBlocking {
        for (stops in 1..3) {
            var calls = 0
            var left = stops
            var began = kotlinx.coroutines.CompletableDeferred<Unit>()
            val w = world(61) { otherwise = Reply.Ok(speakers = true); matchMs = 60_000 }
            w.speakers = PieceSpeakers { _, p -> calls++; if (left > 0) { began.complete(Unit); awaitCancellation() } else matched(p) }
            while (left > 0 && calls < PieceSpeakers.TRIES) {
                val run = launch(Dispatchers.Default) { w.process() }
                kotlinx.coroutines.withTimeout(20_000) { began.await() }
                assertEquals(MaiSplit.MATCHING to RecordingState.UPLOADING, w.reason to w.state)
                run.cancelAndJoin()
                assertTrue("the queue takes it up again", TranscribeQueue.isRunnable(w.row))
                began = kotlinx.coroutines.CompletableDeferred()
                left--
            }
            w.budget = 0
            w.drive()
            assertEquals(RecordingState.TRANSCRIBED, w.state)
            assertEquals("nothing goes out again", 13, w.sent.size)
            assertEquals(13, w.booked.size)
            assertTrue(w.complete)
            assertEquals("once more, then without speakers", stops == 1, w.transcript!!.diarized)
        }
    }

    @Test fun aDeathWhileMatchingSendsNothingAgain() = runBlocking {
        for (deaths in 1..5) {
            val w = world(61) { otherwise = Reply.Ok(speakers = true) }
            var calls = 0
            w.speakers = PieceSpeakers { _, p -> calls++; matched(p) }
            // The process dies with the matcher at work: its result never arrives.
            var left = deaths
            val good = w.speakers
            w.speakers = PieceSpeakers { a, p -> good.match(a, p) }
            w.step = { if (it == "joined" && left-- > 0) throw Death(it) }
            w.drive()
            assertEquals(13, w.sent.size)
            assertEquals("a matcher that takes the process with it is left out", minOf(deaths + 1, PieceSpeakers.TRIES), calls)
            assertEquals(deaths < PieceSpeakers.TRIES, w.transcript!!.diarized)
        }
    }

    // ---- what is shown

    @Test fun progressIsSaid() = runBlocking {
        val w = world(46) { replies += listOf(Reply.Code(520), Reply.Ok()) }
        w.drive()
        assertEquals(listOf(null, "자동으로 다시 보내는 중 · 나눠 보내는 중 · 10개 중 1번째", "자동으로 다시 보내는 중 · 나눠 보내는 중 · 10개 중 2번째"), w.said.take(3))
        val pieces = world(90)
        pieces.drive()
        assertEquals("나눠 보내는 중 · 18개 중 4번째", pieces.said[3])
        val failed = world(46) { otherwise = Reply.Code(520) }
        failed.drive()
        assertEquals("MAI 서버가 처리 중에 응답하지 못했습니다 (520). 요금이 청구됐을 수 있습니다. 다시 시도하면 끝나지 않은 부분만 보냅니다(10개 중 1번째부터). 다른 전사 엔진을 고를 수도 있습니다.", failed.reason)
    }
}
