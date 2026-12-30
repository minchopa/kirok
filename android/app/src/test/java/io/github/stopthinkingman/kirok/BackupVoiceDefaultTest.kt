package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupVoiceDefaultTest {
    @Test
    fun aFileWithoutAPasswordHasNoVoiceUnlessTicked() {
        assertFalse(BackupSettingsPolicy.voiceInFile(null, encrypted = false))
        assertTrue(BackupSettingsPolicy.voiceInFile(true, encrypted = false))
        assertTrue(BackupSettingsPolicy.voiceInFile(null, encrypted = true))
        assertFalse(BackupSettingsPolicy.voiceInFile(false, encrypted = true))
    }
}
