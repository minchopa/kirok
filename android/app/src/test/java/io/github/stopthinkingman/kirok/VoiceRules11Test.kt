package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelFileMover
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttDownloader
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttModelManager
import io.github.stopthinkingman.kirok.util.Hashing
import io.github.stopthinkingman.kirok.voice.VoiceAudioOpenException
import io.github.stopthinkingman.kirok.voice.VoiceAutoLearn
import io.github.stopthinkingman.kirok.voice.VoiceDiag
import io.github.stopthinkingman.kirok.voice.VoiceFail
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Plan
import io.github.stopthinkingman.kirok.voice.VoiceLearner.Outcome
import io.github.stopthinkingman.kirok.voice.VoiceMatcher
import io.github.stopthinkingman.kirok.voice.VoiceMessage.Action
import io.github.stopthinkingman.kirok.voice.VoiceMessages
import io.github.stopthinkingman.kirok.voice.VoiceModelManager
import io.github.stopthinkingman.kirok.voice.VoiceModels
import io.github.stopthinkingman.kirok.voice.attemptVoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** v0.11.0 voice rules without a database: limits, wording, one more extraction, the model file, reason codes. */
class VoiceRules11Test {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun limitsAreInclusive() {
        fun ok(channel: String = "mic", score: Double = 0.90, second: Double = 0.0, consistency: Double = 0.60, ms: Long = 10_000, segments: Int = 2) =
            VoiceAutoLearn.passes(channel, score, second, consistency, ms, segments)
        assertTrue(ok()); assertFalse(ok(score = 0.8999))
        assertTrue(ok(score = 0.90, second = 0.75)); assertFalse(ok(score = 0.90, second = 0.7501))
        assertFalse(ok(consistency = 0.5999)); assertFalse(ok(ms = 9_999)); assertFalse(ok("line"))
        assertFalse("one segment says nothing about a mixed voice", ok(score = 0.99, consistency = 1.0, segments = 1)); assertTrue(ok(segments = 3))
    }

    /** Calls are never added on their own, whatever the score; only the user's confirmation adds one (VoiceBookTest). */
    @Test fun aCallNeverPasses() {
        for (score in listOf(VoiceAutoLearn.CALL_MIN, 0.95, 1.0))
            assertFalse(VoiceAutoLearn.passes("call", score, 0.0, consistency = 1.0, speechMs = 40_000, segments = 5))
        assertTrue(VoiceAutoLearn.passes("mic", 1.0, 0.0, consistency = 1.0, speechMs = 40_000, segments = 5))
    }

    // ---- wording

    @Test fun everyPlanHasItsWords() {
        val expected = mapOf(
            Plan.SKIP_BLANK_NAME to null,
            Plan.SKIP_DEFAULT_LABEL to null,
            Plan.SKIP_DISABLED to ("음성 지문이 꺼져 있어 목소리를 기억하지 못했어요" to Action.TURN_ON),
            Plan.SKIP_RESTORING to ("백업을 복원하는 중이라 목소리를 기억하지 못했어요" to null),
            Plan.SKIP_MODEL_MISSING to ("음성 모델이 없어 목소리를 기억하지 못했어요" to Action.DOWNLOAD),
            Plan.SKIP_TOO_SHORT to ("목소리를 기억하지 못했어요 · 말소리가 5초 이상 필요해요" to null),
            Plan.SKIP_UNRELIABLE to ("목소리를 기억하지 못했어요 · 여러 사람 목소리가 섞였을 수 있어요" to null),
            Plan.SKIP_NO_AUDIO to ("원본 녹음이 없어 목소리를 기억하지 못했어요" to null),
            Plan.SKIP_GONE to ("화자 구분이 바뀌어 이름을 저장하지 않았어요. 다시 확인해 주세요" to null),
            Plan.SKIP_REVOKED to null,
            Plan.USE_STORED to ("목소리를 기억하지 못했어요 · 다시 시도해 주세요" to null),
            Plan.EXTRACT to ("목소리를 기억하지 못했어요 · 다시 시도해 주세요" to null),
        )
        assertEquals("every plan is listed", Plan.entries.toSet(), expected.keys)
        for ((plan, want) in expected) {
            assertEquals("$plan", want, VoiceMessages.forPlan(plan)?.let { it.text to it.action })
            assertEquals("$plan learned", "가람 목소리를 기억했어요", VoiceMessages.forOutcome(Outcome(plan, true, "가람"))?.text)
        }
        assertEquals(listOf("켜기", "받기"), Action.entries.map { it.label })
        assertTrue(VoiceLearnRules.MIN_SPEECH_MS == 5_000L)
    }

    @Test fun severalSpeakersGiveEachReasonOnce() {
        val m = VoiceMessages.forOutcomes(listOf(
            Outcome(Plan.EXTRACT, true, "가람"), Outcome(Plan.SKIP_TOO_SHORT, false, "나래"), Outcome(Plan.USE_STORED, true, "다온"),
            Outcome(Plan.SKIP_TOO_SHORT, false, "라온"), Outcome(Plan.SKIP_BLANK_NAME, false, ""),
        ))
        assertEquals(listOf("가람, 다온 목소리를 기억했어요", "목소리를 기억하지 못했어요 · 말소리가 5초 이상 필요해요"), m.map { it.text })
    }

    // ---- an unreliable voice is extracted once more (§C3-3)

    private fun plan(stored: String?, audio: Boolean = true, ms: Long = 5_000) =
        VoiceLearnRules.plan("가람", "화자 1", enabled = true, modelReady = true, storedDecision = stored, audioAvailable = audio, usableSpeechMs = ms)

    @Test fun anUnreliableVoiceIsExtractedAgainWhenTheUserNamesIt() {
        assertEquals(Plan.EXTRACT, plan(VoiceMatcher.DECISION_UNRELIABLE))
        assertEquals(Plan.SKIP_NO_AUDIO, plan(VoiceMatcher.DECISION_UNRELIABLE, audio = false))
        assertEquals(Plan.SKIP_TOO_SHORT, plan(VoiceMatcher.DECISION_UNRELIABLE, ms = 4_999))
    }

    @Test fun theExtractionRunsOnceAndSaysWhyItFailed() = runBlocking {
        var extracted = 0
        var registered = 0
        suspend fun go(plan: Plan, decision: String?) = VoiceLearnRules.carryOut(plan, { extracted++; decision }, { registered++; true })
        assertEquals(VoiceLearnRules.Learned(Plan.SKIP_UNRELIABLE, false), go(Plan.EXTRACT, VoiceMatcher.DECISION_UNRELIABLE))
        assertEquals(listOf(1, 0), listOf(extracted, registered))
        assertEquals(VoiceLearnRules.Learned(Plan.EXTRACT, true), go(Plan.EXTRACT, VoiceMatcher.DECISION_NONE))
        assertEquals(VoiceLearnRules.Learned(Plan.EXTRACT, false), go(Plan.EXTRACT, null))
        assertEquals(listOf(3, 1), listOf(extracted, registered))
        assertEquals(VoiceLearnRules.Learned(Plan.USE_STORED, true), go(Plan.USE_STORED, null))
        assertEquals(VoiceLearnRules.Learned(Plan.SKIP_DISABLED, false), go(Plan.SKIP_DISABLED, null))
        assertEquals(listOf(3, 2), listOf(extracted, registered))
    }

    // ---- "맞아요" and 저장 (§C3-1)

    @Test fun theSettingsSayWhatIsOnNow() {
        assertTrue("자동으로 보강됩니다" in VoiceMessages.settingsFooter(true, true))
        VoiceMessages.settingsFooter(true, false).let { assertTrue(it, "보강이 꺼져 있어" in it && "보강됩니다" !in it) }
        assertFalse("보강" in VoiceMessages.settingsFooter(false, true))
    }

    @Test fun onlyWhatWasChangedCountsAsTyped() {
        val initial = mapOf("A" to "가람", "B" to "나래", "C" to "")
        // Names left as they are come from VoiceStatus.again (VoiceStatusTest).
        assertEquals(mapOf("C" to "다온"), VoiceLearnRules.namesToSave(initial, initial + ("C" to "다온"), emptySet(), emptySet()))
        // A confirmed with its own chip: already saved.
        assertEquals(emptyMap<String, String>(), VoiceLearnRules.namesToSave(initial, initial, emptySet(), setOf("A")))
        assertEquals(mapOf("A" to "나래", "B" to "나래"), VoiceLearnRules.namesToSave(initial, initial + ("A" to "나래"), setOf("A", "B"), emptySet()))
    }

    // ---- the model file (§C1)

    private val bytes = ByteArray(5_000) { (it * 31).toByte() }
    private val sha = Hashing.sha256Hex(bytes.inputStream())
    private fun old(content: ByteArray? = bytes) = File(tmp.newFolder(), "old.onnx").also { f -> content?.let(f::writeBytes) }
    private fun target(content: ByteArray? = null) = File(tmp.newFolder(), "store/model.onnx").also { f -> content?.let { f.parentFile!!.mkdirs(); f.writeBytes(it) } }
    private fun adopt(o: File, t: File) = ModelFileMover.adopt(o, t, bytes.size.toLong(), sha)

    @Test fun aVerifiedFileMovesAndIsNotDownloadedAgain() = runBlocking {
        val o = old(); val base = tmp.newFolder(); val t = File(base, "voice/model.onnx")
        assertTrue(adopt(o, t))
        assertFalse(o.exists()); assertTrue(t.readBytes().contentEquals(bytes))
        MockWebServer().use { server ->
            server.start()
            SttDownloader(base, OkHttpClient()).install("voice", server.url("/m.onnx").toString(), sha, bytes.size.toLong(), bytes.size.toLong(), mapOf("model" to "model.onnx"))
            assertEquals("requests", 0, server.requestCount)
        }
    }

    @Test fun theOldFileGoesOnlyNextToAVerifiedNewOne() {
        val damaged = bytes.copyOf().also { it[7] = 1 }
        old().let { o -> val t = target(bytes); assertTrue(adopt(o, t)); assertFalse(o.exists()); assertTrue(t.isFile) }
        // The new one is damaged or cut off: the good old one replaces it.
        for (bad in listOf(damaged, bytes.copyOf(100))) old().let { o -> val t = target(bad); assertTrue(adopt(o, t)); assertTrue(t.readBytes().contentEquals(bytes)); assertFalse(o.exists()) }
        // The old one is damaged: nothing moves and nothing is deleted.
        for (bad in listOf(damaged, bytes.copyOf(100))) old(bad).let { o -> val t = target(); assertFalse(adopt(o, t)); assertTrue(o.exists()); assertFalse(t.exists()) }
        old(null).let { o -> val t = target(bytes); assertFalse(adopt(o, t)); assertTrue(t.isFile) }
    }

    @Test fun aMoveThatFailsLosesNothing() {
        val o = old()
        val t = File(tmp.newFolder(), "blocked/model.onnx").also { it.parentFile!!.writeText("a file where the folder should be") }
        assertFalse(adopt(o, t))
        assertTrue(o.readBytes().contentEquals(bytes))
    }

    @Test fun aCutOffSingleFileModelIsNotReady() {
        val base = tmp.newFolder()
        File(base, "voice").mkdirs(); File(base, "voice/model.onnx").writeBytes(bytes.copyOf(100))
        assertFalse(SttDownloader(base, OkHttpClient()).isReady("voice", listOf("model.onnx"), bytes.size.toLong()))
    }

    private val catalog = SttCatalog.parse(File("src/main/assets/stt-catalog.json").readText())!!

    /** A phone that transcribes on the device has this file already: same directory, name and content, so 0 bytes more. */
    @Test fun voiceFingerprintsAndSpeakerSeparationShareOneFile() {
        val s = catalog.support(VoiceModels.default.storeId)!!
        val v = VoiceModels.default
        assertEquals(listOf(v.fileName), s.requiredFiles)
        assertEquals(listOf(v.sha256, v.sizeBytes, v.url), listOf(s.sha256, s.downloadBytes, s.url))
        assertEquals(v.sizeBytes, s.exactBytes)
        assertNull(catalog.support("pyannote-segmentation-3.0")!!.exactBytes)
        for (m in VoiceModels.candidates) {
            assertEquals(File("files/models/${m.id}.onnx"), VoiceModelManager.legacyFile(File("files"), m.storeId))
            assertNotNull(VoiceModelManager.SUPPORT.single { it.id == m.storeId })
        }
        assertNull(VoiceModelManager.legacyFile(File("files"), "silero-vad"))
    }

    @Test fun theVoiceModelCannotBeDeletedWhileInUse() {
        val camp = VoiceModels.default.storeId
        assertNotNull(SttModelManager.supportDeleteBlock(camp, catalog, voiceModel = camp, modelsInUse = emptySet()))
        assertNull(SttModelManager.supportDeleteBlock(camp, catalog, voiceModel = null, modelsInUse = emptySet()))
        assertNull(SttModelManager.supportDeleteBlock("silero-vad", catalog, voiceModel = camp, modelsInUse = emptySet()))
        assertNotNull(SttModelManager.supportDeleteBlock(camp, catalog, voiceModel = null, modelsInUse = setOf(catalog.models.first { camp in it.requires }.id)))
    }

    // ---- reason codes (§C5)

    @Test fun onlyTheCodeIsLogged() = runBlocking {
        val before = VoiceDiag.sink
        val log = mutableListOf<String>()
        VoiceDiag.sink = { log += it }
        try {
            assertNull(attemptVoice(VoiceFail.DECODE) { throw IllegalStateException("가람 content://private 0.93") })
            assertNull(attemptVoice(VoiceFail.DECODE) { throw VoiceAudioOpenException(java.io.IOException("path")) })
            assertEquals(7, attemptVoice(VoiceFail.DB) { 7 })
            assertTrue(runCatching { attemptVoice(VoiceFail.DB) { throw CancellationException("stop") } }.exceptionOrNull() is CancellationException)
            assertEquals(listOf("DECODE", "AUDIO_OPEN"), log)
            assertEquals(listOf("TIMEOUT", "AUDIO_OPEN", "DECODE", "EMBED", "TOO_SHORT", "INCONSISTENT", "DB"), VoiceFail.entries.map { it.name })
        } finally {
            VoiceDiag.sink = before
        }
    }
}
