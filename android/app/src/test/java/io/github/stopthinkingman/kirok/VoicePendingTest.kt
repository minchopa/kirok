package io.github.stopthinkingman.kirok

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.ui.voice.SelfVoice
import io.github.stopthinkingman.kirok.voice.PendingVoice
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Plan
import io.github.stopthinkingman.kirok.voice.VoiceLearner
import io.github.stopthinkingman.kirok.voice.VoiceMessage
import io.github.stopthinkingman.kirok.voice.VoiceMessages
import io.github.stopthinkingman.kirok.voice.VoicePending
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Names saved while the voice model is missing: learned later, once, under the name they have then. */
class VoicePendingTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun words(vararg speakers: String?) = Transcript("x", speakers.mapIndexed { i, s -> TranscriptWord("가", i * 10L, i * 10L + 5, s) }, diarized = true)
    private val t = words("A", "B")
    private val key = VoicePending.key(t)
    private fun entry(id: Long = 1, speaker: String = "A", self: Boolean = false, tries: Int = 0) = PendingVoice(id, speaker, key, self, tries)
    private fun alias(name: String, origin: String = "user", profile: Long? = null) = SpeakerAliasEntity(1, "A", name, origin, profileId = profile)
    private fun now(a: SpeakerAliasEntity? = alias("가람"), profile: String? = null) = VoicePending.Now(true, key = key, alias = a, profileName = profile)

    private fun settings(block: suspend (SettingsRepository) -> Unit) {
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val file = File(tmp.root, "s.preferences_pb")
            val repo = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { file }, PlainCipher()) {}
            runBlocking { block(repo) }
        } finally {
            scope.cancel()
        }
    }

    /** The phone: rows as they are now, and a book that counts what was learned. */
    private inner class Phone(val repo: SettingsRepository) : VoicePending.Env {
        var model = true
        var state: (PendingVoice) -> VoicePending.Now = { now() }
        val learned = mutableListOf<String>()
        var outcome: (String) -> VoiceLearner.Outcome = { VoiceLearner.Outcome(Plan.EXTRACT, true, it) }
        override suspend fun usable() = repo.current().let { it.voiceIdEnabled && !it.restoreInProgress } && model
        override suspend fun all() = repo.voicePending()
        override suspend fun change(p: PendingVoice, to: PendingVoice?) { repo.changeVoicePending(p, to) }
        override suspend fun now(p: PendingVoice) = state(p)
        override suspend fun learn(p: PendingVoice, name: String, isSelf: Boolean) = outcome(name).also { if (it.learned) learned += "${p.recordingId}/${p.speaker}=$name${if (isSelf) "*" else ""}" }
        suspend fun run() { val kept = mutableSetOf<PendingVoice>(); while (VoicePending.learnNext(this, kept) != null) Unit }
    }

    @Test fun whatHappensToAnEntry() {
        fun next(p: PendingVoice = entry(), n: VoicePending.Now = now()) = VoicePending.next(p, n)
        assertEquals(VoicePending.Next.Learn("가람", false), next())
        assertEquals("the name it has now", VoicePending.Next.Learn("나래", false), next(n = now(alias("나래"))))
        assertEquals(VoicePending.Next.Learn("나", true), next(entry(self = true), now(alias("나"))))
        assertEquals("no longer me", VoicePending.Next.Learn("가람", false), next(entry(self = true)))
        val drop = mapOf(
            "deleted for good" to (entry() to VoicePending.Now(false)),
            "transcribed or separated again" to (entry() to now().copy(key = VoicePending.key(words("B", "A")))),
            "no transcript" to (entry() to now().copy(key = null)),
            "name removed" to (entry() to now(null)), "blank" to (entry() to now(alias(" "))), "default" to (entry() to now(alias("화자 2"))),
            "a guess" to (entry() to now(alias("가람", "ai"))), "a match" to (entry() to now(alias("가람", "voice"))),
            "learned already" to (entry() to now(alias("가람", "voice", 7), "가람")),
            "ended the process three times" to (entry(tries = 3) to now()),
        )
        drop.forEach { (why, c) -> assertEquals(why, VoicePending.Next.Drop, next(c.first, c.second)) }
        assertEquals("the deletion can be undone", VoicePending.Next.Keep, next(n = now().copy(deleted = true)))
    }

    @Test fun theKeyIsAboutSpeakersNotOnlyWords() {
        assertEquals(key, VoicePending.key(words("A", "B")))
        assertNotEquals("same words, other speakers", key, VoicePending.key(words("A", "A")))
    }

    @Test fun atMostFiftyAndOnePerSpeaker() {
        var all = emptyList<PendingVoice>()
        for (i in 1L..60) all = VoicePending.add(all, entry(i))
        assertEquals(11L..60L, all.first().recordingId..all.last().recordingId)
        assertEquals(50, all.size)
        all = VoicePending.add(all, entry(11, self = true))
        assertEquals(50 to entry(11, self = true), all.size to all.last())
        assertEquals(all, VoicePending.parse(VoicePending.encode(all)))
        assertEquals(emptyList<PendingVoice>(), VoicePending.parse("broken"))
    }

    @Test fun savedOnlyWhileOnAndGoneWhenTurnedOff() = settings { repo ->
        assertFalse("never turned on", repo.addVoicePending(entry()))
        repo.turnVoiceOn(agreed = true)
        assertTrue(repo.addVoicePending(entry()))
        repo.turnVoiceOff()
        assertEquals(emptyList<PendingVoice>(), repo.voicePending())
        assertFalse(repo.addVoicePending(entry()))
        repo.turnVoiceOn(agreed = true)
        assertEquals("nothing comes back", emptyList<PendingVoice>(), repo.voicePending())
    }

    @Test fun noNameIsStored() = settings { repo ->
        repo.turnVoiceOn(agreed = true); repo.addVoicePending(entry())
        val file = File(tmp.root, "s.preferences_pb").readText()
        assertTrue("recordingId" in file)
        assertFalse("가람" in file)
    }

    @Test fun learnedOnceWhenTheModelIsThere() = settings { repo ->
        repo.turnVoiceOn(agreed = true)
        val x = Phone(repo).apply { model = false }
        repo.addVoicePending(entry(1)); repo.addVoicePending(entry(1, "B")); repo.addVoicePending(entry(2, self = true))
        x.state = { if (it.isSelf) now(alias("나")) else now() }
        x.run()
        assertEquals(emptyList<String>() to 3, x.learned to repo.voicePending().size)
        x.model = true
        x.run(); x.run()
        assertEquals(listOf("1/A=가람", "1/B=가람", "2/A=나*"), x.learned)
        assertEquals(emptyList<PendingVoice>(), repo.voicePending())
    }

    @Test fun theProcessEndsInTheMiddle() = settings { repo ->
        repo.turnVoiceOn(agreed = true); repo.addVoicePending(entry())
        val x = Phone(repo)
        class Killed : Error()
        // While the voice is computed: tried again, but not for ever.
        x.outcome = { throw Killed() }
        repeat(3) { n -> runCatching { x.run() }; assertEquals(n + 1, repo.voicePending().single().tries) }
        x.outcome = { VoiceLearner.Outcome(Plan.EXTRACT, true, it) }
        x.run()
        assertEquals(emptyList<String>() to emptyList<PendingVoice>(), x.learned to repo.voicePending())
        // After it was stored and before the entry was removed: only removed.
        repo.addVoicePending(entry())
        x.state = { now(alias("가람", "voice", 7), "가람") }
        x.run()
        assertEquals(emptyList<String>() to emptyList<PendingVoice>(), x.learned to repo.voicePending())
    }

    @Test fun restoreTurnOffAndANewNameInBetween() = settings { repo ->
        repo.turnVoiceOn(agreed = true); repo.addVoicePending(entry(1)); repo.addVoicePending(entry(2))
        val x = Phone(repo)
        repo.setRestoreInProgress(true); x.run()
        assertEquals(2 to emptyList<String>(), repo.voicePending().size to x.learned)
        repo.setRestoreInProgress(false)
        x.outcome = { VoiceLearner.Outcome(Plan.SKIP_RESTORING, false, it) }; x.run()
        assertEquals("not a failed attempt", listOf(0, 0), repo.voicePending().map { it.tries })
        // The first is learned, then the feature is turned off: the second is not.
        x.outcome = { name -> VoiceLearner.Outcome(Plan.EXTRACT, true, name).also { runBlocking { repo.turnVoiceOff() } } }
        x.run()
        assertEquals(listOf("1/A=가람"), x.learned)
        assertEquals(emptyList<PendingVoice>(), repo.voicePending())
        // Saved again while it is being learned: the new entry stays.
        repo.turnVoiceOn(agreed = true); repo.addVoicePending(entry(1)); x.learned.clear()
        x.outcome = { name -> VoiceLearner.Outcome(Plan.EXTRACT, true, name).also { runBlocking { repo.addVoicePending(entry(1, self = true)) } } }
        VoicePending.learnNext(x, mutableSetOf())
        assertEquals(listOf(entry(1, self = true)), repo.voicePending())
    }

    @Test fun oneThatFailsOrIsInTheTrashDoesNotStopTheOthers() = settings { repo ->
        repo.turnVoiceOn(agreed = true); (1L..3L).forEach { repo.addVoicePending(entry(it)) }
        val x = Phone(repo)
        x.state = { if (it.recordingId == 1L) now().copy(deleted = true) else now(alias(if (it.recordingId == 2L) "짧은" else "가람")) }
        x.outcome = { if (it == "짧은") VoiceLearner.Outcome(Plan.SKIP_TOO_SHORT, false, it) else VoiceLearner.Outcome(Plan.EXTRACT, true, it) }
        x.run()
        assertEquals(listOf("3/A=가람"), x.learned)
        assertEquals("the deletion can be undone", listOf(1L), repo.voicePending().map { it.recordingId })
    }

    // ---- words

    @Test fun whatIsSaidWhenANameHasToWait() {
        fun o(w: VoiceLearner.Waits?) = VoiceMessages.forOutcome(VoiceLearner.Outcome(Plan.SKIP_MODEL_MISSING, false, "가람", w))!!
        assertEquals(VoiceMessage.Action.DOWNLOAD, o(VoiceLearner.Waits.MODEL).action)
        assertNull("on its way already", o(VoiceLearner.Waits.DOWNLOAD).action)
        assertNull(o(VoiceLearner.Waits.RESTORE).action)
        assertEquals("several names, one line", 1, VoiceMessages.forOutcomes(List(3) { VoiceLearner.Outcome(Plan.SKIP_MODEL_MISSING, false, "$it", VoiceLearner.Waits.DOWNLOAD) }).size)
    }

    @Test fun theLineUnderTheNames() {
        assertEquals("음성 지문을 켜면 다음 녹음부터 이름을 자동으로 표시합니다" to VoiceMessage.Action.TURN_ON, VoiceMessages.footer(false, ModelState.Ready).let { it.text to it.action })
        assertEquals("모델을 받는 중 · 끝나면 방금 저장한 이름을 기억합니다" to null, VoiceMessages.footer(true, ModelState.Queued).let { it.text to it.action })
        assertEquals("이름을 저장하면 그 화자의 목소리를 이 기기에 기억합니다." to null, VoiceMessages.footer(true, ModelState.Ready).let { it.text to it.action })
        for (m in listOf(ModelState.Absent, ModelState.Failed("x"))) assertEquals(VoiceMessage.Action.DOWNLOAD, VoiceMessages.footer(true, m).action)
        assertTrue("Wi‑Fi" in VoiceMessages.footer(true, ModelState.WaitingWifi).text)
    }

    @Test fun registeringMyVoiceStepByStep() {
        assertEquals(listOf(SelfVoice.Step.CONSENT, SelfVoice.Step.CONSENT, SelfVoice.Step.MODEL, SelfVoice.Step.RECORD),
            listOf(false to false, false to true, true to false, true to true).map { (on, ready) -> SelfVoice.step(on, ready) })
        val said = listOf(SelfVoice.stoppedAt(SelfVoice.Step.CONSENT, null), SelfVoice.stoppedAt(SelfVoice.Step.MODEL, ModelState.Queued),
            SelfVoice.stoppedAt(SelfVoice.Step.MODEL, ModelState.Failed("x")), SelfVoice.stoppedAt(SelfVoice.Step.RECORD, ModelState.Ready))
        assertEquals("each place has its own words", 4, said.distinct().size)
        assertTrue(said.drop(1).all { "내 목소리 등록" in it })
    }

    @Test fun theCardAboutRestoredVoices() = settings { repo ->
        val s = AppSettings()
        assertTrue(VoiceMessages.offerRestored(s, 2))
        assertFalse("none", VoiceMessages.offerRestored(s, 0))
        assertFalse("still restoring", VoiceMessages.offerRestored(s.copy(restoreInProgress = true), 2))
        assertTrue("later", VoiceMessages.offerRestored(repo.current(), 2))
        repo.closeVoiceRestored(); assertFalse("closed once", VoiceMessages.offerRestored(repo.current(), 2))
        for (on in listOf(true, false)) {
            if (on) repo.turnVoiceOn(agreed = true) else repo.turnVoiceOff()
            assertFalse("decided", VoiceMessages.offerRestored(repo.current().copy(voiceRestoredClosed = false), 2))
        }
    }
}
