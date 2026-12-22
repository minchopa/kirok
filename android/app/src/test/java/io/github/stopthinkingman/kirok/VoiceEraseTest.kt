package io.github.stopthinkingman.kirok

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.voice.VoiceErase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Turning voice fingerprints off erases every one of them and nothing else. */
class VoiceEraseTest {
    private fun db() = BackupTestDb().apply {
        recording(this, 1)
        recording(this, 2)
        exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (1, '화자 가', 0, 1, 1)")
        exec("INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs) VALUES (1, 'm', 1, X'00', 'mic', 1, 1)")
        // Recording 2 was only identified: an embedding without any profile.
        for (id in 1..2) exec("INSERT INTO speaker_voice (recordingId, speaker, modelId, vector, channel, speechMs, consistency, decision, createdAtMs) VALUES ($id, 'A', 'm', X'00', 'mic', 1, 1.0, 'none', 1)")
        exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, profileId) VALUES (1, 'A', '화자 가', 'voice', 1)")
        exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, profileId) VALUES (2, 'A', '직접 쓴 이름', 'user', NULL)")
    }

    private fun BackupTestDb.fingerprints() =
        listOf("voice_profiles", "voice_samples", "speaker_voice").sumOf { count("SELECT COUNT(*) FROM $it") } +
            count("SELECT COUNT(*) FROM speaker_aliases WHERE profileId IS NOT NULL")

    private fun BackupTestDb.kept() =
        query("SELECT id, mediaUri, transcriptText, transcriptJson, summaryText, title FROM recordings ORDER BY id") +
            query("SELECT recordingId, speaker, alias, origin FROM speaker_aliases ORDER BY recordingId")

    @Test
    fun turningOffErasesFingerprintsAndKeepsRecordingsAndNames() = runBlocking {
        db().use { d ->
            val before = d.kept()
            assertTrue(d.fingerprints() > 0)
            var enabled = true
            assertTrue(VoiceErase.turnOff({ d.tx { VoiceErase.SQL.forEach(d::exec) } }) { enabled = it })
            assertFalse(enabled)
            assertEquals(0L, d.fingerprints())
            assertEquals(before, d.kept())
        }
    }

    @Test
    fun whatARunningIdentificationSavesBeforeTheSwitchIsOffIsErasedToo() = runBlocking {
        db().use { d ->
            val done = VoiceErase.turnOff({ d.tx { VoiceErase.SQL.forEach(d::exec) } }) {
                d.exec("INSERT INTO speaker_voice (recordingId, speaker, modelId, vector, channel, speechMs, consistency, decision, createdAtMs) VALUES (1, 'B', 'm', X'00', 'mic', 1, 1.0, 'none', 1)")
            }
            assertTrue(done)
            assertEquals(0L, d.fingerprints())
        }
    }

    @Test
    fun aFailedEraseIsNotReportedAsDoneAndStaysOn() = runBlocking {
        for (failAt in 1..2) {
            var enabled = true
            var n = 0
            assertFalse("erase $failAt fails", VoiceErase.turnOff({ if (++n == failAt) throw IllegalStateException("disk") }) { enabled = it })
            assertTrue("erase $failAt fails", enabled)
        }
        assertFalse("the switch cannot be saved", VoiceErase.turnOff({}) { throw java.io.IOException("disk") })
    }

    // ---- fingerprints left behind a switch that is already off (app start, end of a restore)

    @get:Rule val tmp = TemporaryFolder()

    /** A database with fingerprints next to the app's own settings store on a real file. */
    private fun leftovers(raw: ByteArray? = null, block: suspend (BackupTestDb, SettingsRepository) -> Unit) = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val file = File(tmp.newFolder(), "s.preferences_pb")
        raw?.let(file::writeBytes)
        val repo = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { file }, PlainCipher()) {}
        try {
            db().use { block(it, repo) }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun BackupTestDb.start(off: suspend () -> Boolean): Boolean =
        VoiceErase.eraseLeftovers(this, { b -> tx { runBlocking { b() } } }, off)

    private fun BackupTestDb.marks() =
        query("SELECT * FROM backup_dirty ORDER BY recordingId") + query("SELECT * FROM backup_meta") + query("SELECT total_changes() AS n")

    @Test
    fun startErasesWhatAnOlderVersionLeftAfterTheSwitchWasTurnedOff() = leftovers { d, repo ->
        repo.setVoiceIdEnabled(true)
        repo.setVoiceIdEnabled(false)
        val before = d.kept()
        assertTrue(d.start(repo::voiceTurnedOff))
        assertEquals(0L, d.fingerprints())
        assertEquals(before, d.kept())
    }

    @Test
    fun startFindsEveryKindOfLeftoverByItself() = leftovers { d, repo ->
        repo.setVoiceIdEnabled(false)
        d.exec("DELETE FROM voice_samples")
        d.exec("DELETE FROM voice_profiles")
        d.exec("DELETE FROM speaker_voice WHERE recordingId = 1")
        d.exec("UPDATE speaker_aliases SET profileId = NULL")
        assertEquals(1L, d.fingerprints())
        assertTrue(d.start(repo::voiceTurnedOff))
        assertEquals(0L, d.fingerprints())
    }

    @Test
    fun aSecondStartWritesNothing() = leftovers { d, repo ->
        repo.setVoiceIdEnabled(false)
        assertTrue(d.start(repo::voiceTurnedOff))
        val marks = d.marks()
        assertFalse(d.start(repo::voiceTurnedOff))
        assertEquals(marks, d.marks())
    }

    @Test
    fun startKeepsFingerprintsWhileTheSwitchIsOn() = leftovers { d, repo ->
        val before = d.fingerprints()
        repo.setVoiceIdEnabled(true)
        assertFalse(d.start(repo::voiceTurnedOff))
        assertEquals(before, d.fingerprints())
    }

    @Test
    fun startKeepsFingerprintsWhenTheSettingsCannotBeRead() = leftovers(raw = ByteArray(64) { 0x7F }) { d, repo ->
        val before = d.fingerprints()
        assertTrue("the store reports the damage instead of defaults", runCatching { repo.current() }.isFailure)
        assertFalse(d.start(repo::voiceTurnedOff))
        assertEquals(before, d.fingerprints())
    }

    /** Lost settings and a new phone with restored voices look the same: the switch has no stored value. */
    @Test
    fun startKeepsFingerprintsWhenTheSwitchWasNeverSet() = leftovers { d, repo ->
        val before = d.fingerprints()
        assertFalse(repo.current().voiceIdEnabled)
        assertFalse(d.start(repo::voiceTurnedOff))
        assertEquals(before, d.fingerprints())
    }

    @Test
    fun startKeepsFingerprintsWhenTheSwitchIsTurnedOnRightAfterTheFirstCheck() = leftovers { d, repo ->
        repo.setVoiceIdEnabled(false)
        val before = d.fingerprints()
        var asked = 0
        assertFalse(d.start { repo.voiceTurnedOff().also { if (++asked == 1) repo.setVoiceIdEnabled(true) } })
        assertEquals(2, asked)
        assertEquals(before, d.fingerprints())
    }

    @Test
    fun aRunningOrCutOffRestoreKeepsFingerprintsUntilItEnds() = leftovers { d, repo ->
        repo.setVoiceIdEnabled(false)
        repo.setRestoreInProgress(true)
        val before = d.fingerprints()
        assertFalse(d.start(repo::voiceTurnedOff))
        assertEquals(before, d.fingerprints())
        repo.setRestoreInProgress(false)
        assertTrue(d.start(repo::voiceTurnedOff))
        assertEquals(0L, d.fingerprints())
    }

    @Test
    fun aFailedStartErasesNothingAndTheNextStartTriesAgain() = leftovers { d, repo ->
        repo.setVoiceIdEnabled(false)
        val before = d.fingerprints()
        d.exec("CREATE TRIGGER broken BEFORE DELETE ON voice_profiles BEGIN SELECT RAISE(ABORT, 'disk'); END")
        assertFalse(d.start(repo::voiceTurnedOff))
        assertEquals("rolled back as a whole", before, d.fingerprints())
        d.exec("DROP TRIGGER broken")
        assertTrue(d.start(repo::voiceTurnedOff))
        assertEquals(0L, d.fingerprints())
    }
}
