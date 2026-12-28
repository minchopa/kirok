package io.github.stopthinkingman.kirok

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Voice fingerprints are turned on only after the consent text was shown. Read from the sources of every flavor: who writes
 * the switch, who calls that, and so on up to the one function behind the consent screen. A new way in fails here.
 */
class VoiceConsentPathTest {
    // A text, a character or a comment. The media type of all audio files looks like the start of a comment.
    private val token = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\n])*\"|'(?:\\\\.|[^'\\\\\n])'|/\\*[\\s\\S]*?\\*/|//[^\n]*")

    private val sources = File("src").walkTopDown()
        .filter { it.extension == "kt" && it.toPath().none { p -> p.toString().lowercase().let { n -> n.startsWith("test") || n.startsWith("androidtest") } } }
        .associate { it.path.replace('\\', '/').substringAfter("stopthinkingman/kirok/") to code(it.readText()) }

    /** Without comments and imports. */
    private fun code(s: String) = token.replace(s) { if (it.value.startsWith("/")) "" else it.value }
        .replace(Regex("(?m)^import .*$"), "")

    /** "file: line" of each place [what] occurs in. */
    private fun places(what: Regex) = sources.flatMap { (f, s) -> s.lines().filter(what::containsMatchIn).map { "$f: ${it.trim()}" } }.sorted()

    @Test fun theSourcesAreRead() {
        assertTrue("${sources.size}", sources.size > 100)
        assertTrue("data/prefs/SettingsRepository.kt" in sources)
        assertEquals("a(\"audio/*\"); b() \nc(\"//\") ", code("a(\"audio/*\"); b() // x\nc(\"//\") /* \"y */"))
    }

    @Test fun theSwitchIsWrittenInTwoPlaces() {
        assertEquals(listOf(
            "data/prefs/SettingsRepository.kt: suspend fun turnVoiceOff() = store.edit { it[K.VOICE_ID] = false; it.remove(K.VOICE_PENDING); it[K.VOICE_OFF_COUNT] = (it[K.VOICE_OFF_COUNT] ?: 0) + 1 }",
            "data/prefs/SettingsRepository.kt: suspend fun turnVoiceOn(agreed: Boolean) = store.edit { it[K.VOICE_ID] = true; if (agreed) it[K.VOICE_AUTO_AGREED] = true }",
        ), places(Regex("""\bVOICE_ID\s*\]\s*=[^=]""")))
        // No other name for the key, and no other way to reach it.
        assertEquals(listOf("data/prefs/SettingsRepository.kt: val VOICE_ID = booleanPreferencesKey(\"voice_id_enabled\")"),
            places(Regex("voice_id_enabled")).filterNot { it.startsWith("data/backup/BackupSettingsPolicy.kt") })
        assertEquals("every line with the key: its name, two reads for the settings, on, off, the queue, the erase", 7, places(Regex("""\bVOICE_ID\b""")).size)
        assertTrue("a restore never sets it", "voice_id_enabled" !in io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy.RESTORABLE)
    }

    /** Agreeing to the text is the only thing that is ever recorded as agreed; a failed erase puts back the switch alone. */
    @Test fun onlyTheConsentScreenAgreesToAutomaticSamples() {
        assertEquals("written with the switch only", 1, places(Regex("""\bVOICE_AUTO_AGREED\s*\]\s*=[^=]""")).size)
        assertEquals(listOf("false", "true"), places(Regex("""turnVoiceOn\(agreed = """)).map { Regex("agreed = (\\w+)").find(it)!!.groupValues[1] }.sorted())
        assertTrue("v110_voice_auto_agreed" !in io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy.RESTORABLE)
        assertTrue("voice_auto_learn" !in io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy.RESTORABLE)
    }

    @Test fun onlyTheConsentScreenTurnsItOn() {
        // The second one puts the switch back when erasing failed: it was on, and what it stands for is still stored.
        assertEquals(listOf("voice/VoiceLearner.kt", "voice/VoiceLearner.kt"), callers("turnVoiceOn"))
        assertEquals(listOf("ui/voice/VoiceConsent.kt"), callers("turnOnInBackground"))
        assertEquals(listOf("ui/voice/VoiceConsent.kt"), callers("agree"))
        // The button that agrees is next to the text wherever it is used.
        val buttons = sources.filter { (_, s) -> Regex("""\bVoiceConsentButton\b""").containsMatchIn(s) }
        assertEquals(setOf("ui/voice/VoiceConsent.kt", "ui/onboarding/OnboardingScreen.kt", "ui/home/StartChecklist.kt"), buttons.keys)
        buttons.forEach { (f, s) -> assertTrue(f, Regex("""\bVoiceConsentText\(\)""").containsMatchIn(s)) }
    }

    /** What the text promises is what the code does: VoiceIdentifier stores, VoiceErase and VoiceStore.deleteProfile erase. */
    @Test fun theTextSaysWhatIsStoredAndWhenItGoes() {
        val t = io.github.stopthinkingman.kirok.ui.voice.VoiceConsent.text(27)
        for (fact in listOf(
            "녹음마다(통화 포함)", "이 기기에 저장", "전사·요약 서버로는 보내지 않습니다", "백업에 포함하면 등록된 목소리가 백업에도 저장",
            "끄면 이 기기의 음성 지문이 모두 지워집니다", "삭제하면 그 목소리의 샘플이 지워지고", "녹음별 음성 지문은 녹음을 삭제하거나 기능을 끌 때",
            "마이크 녹음에서", "통화 녹음은 자동 보강하지 않습니다", "약 27 MB",
        )) assertTrue(fact, fact in t)
    }

    private fun callers(name: String) = places(Regex("""\b$name\b""")).filterNot { "fun $name" in it }.map { it.substringBefore(":") }
}
