package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.long
import kotlinx.coroutines.CancellationException

/** Turning voice fingerprints off erases them (PRIVACY_POLICY.md). Recordings, transcripts and speaker names stay. */
object VoiceErase {
    /** Everything computed from a voice, and the links to it. Run in one transaction. */
    val SQL = listOf(
        "UPDATE speaker_aliases SET profileId = NULL WHERE profileId IS NOT NULL",
        "DELETE FROM speaker_voice",
        "DELETE FROM voice_samples",
        "DELETE FROM voice_profiles",
    )

    /** 1 when [SQL] would change a row. Asked first, so that a clean start writes nothing and marks no backup change. */
    private const val ANY_LEFT = "SELECT EXISTS (SELECT 1 FROM voice_profiles) OR EXISTS (SELECT 1 FROM voice_samples) " +
        "OR EXISTS (SELECT 1 FROM speaker_voice) OR EXISTS (SELECT 1 FROM speaker_aliases WHERE profileId IS NOT NULL)"

    /**
     * Every app start and after a restore: erases what is still stored although the user turned the feature off (older
     * versions kept it, an erase was cut off, a backup brought it back). [turnedOff] must be true only for a switch that
     * was read as off with no restore running; it is asked again inside the transaction. True: something was erased.
     * On a failure everything stays as it was and the next start tries again.
     */
    suspend fun eraseLeftovers(
        sql: BackupSql,
        tx: suspend (suspend () -> Boolean) -> Boolean,
        turnedOff: suspend () -> Boolean,
    ): Boolean = try {
        turnedOff() && tx {
            val erase = turnedOff() && sql.long(ANY_LEFT) == 1L
            if (erase) SQL.forEach { sql.exec(it) }
            erase
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * Erases first, so that a crash in between never leaves "off" with fingerprints still stored; then again for what
     * a running identification saved until the switch was off. False: something failed and the feature is still on.
     */
    suspend fun turnOff(erase: suspend () -> Unit, setEnabled: suspend (Boolean) -> Unit): Boolean = try {
        erase()
        setEnabled(false)
        try {
            erase()
            true
        } catch (e: Exception) {
            setEnabled(true)
            throw e
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}
