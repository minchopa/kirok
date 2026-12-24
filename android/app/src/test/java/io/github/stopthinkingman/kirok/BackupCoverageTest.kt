package io.github.stopthinkingman.kirok

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import io.github.stopthinkingman.kirok.BackupSamples.children
import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupRows
import io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.BackupTables
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.UnitObject
import io.github.stopthinkingman.kirok.data.prefs.SecretCipher
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPInputStream

/** Reversible stand-in for the Keystore cipher (JVM has no Android Keystore). */
class PlainCipher : SecretCipher {
    override fun encrypt(plain: String) = "enc:" + plain.reversed()
    override fun decrypt(encoded: String) = encoded.removePrefix("enc:").reversed()
}

/** U-1: every DataStore key, Room table and column is classified; `enc_*` keys are secrets. */
class BackupCoverageTest {
    private fun keyNames(): Set<String> {
        val k = SettingsRepository.K::class.java
        return k.declaredFields.filter { Preferences.Key::class.java.isAssignableFrom(it.type) }
            .map { f -> f.isAccessible = true; (f.get(SettingsRepository.K) as Preferences.Key<*>).name }.toSet()
    }

    @Test
    fun everySettingsKeyIsClassified() {
        val names = keyNames()
        assertTrue("reflection found the keys", names.size > 40)
        val r = BackupSettingsPolicy.RESTORABLE; val d = BackupSettingsPolicy.DEVICE; val s = BackupSettingsPolicy.SECRET
        assertEquals("unclassified: ${names - (r + d + s)}", emptySet<String>(), names - (r + d + s))
        assertEquals("stale entries", emptySet<String>(), (r + d + s) - names)
        assertTrue("groups overlap", (r intersect d).isEmpty() && (r intersect s).isEmpty() && (d intersect s).isEmpty())
        names.filter { it.startsWith("enc_") }.forEach { assertTrue("$it must be secret", it in s) }
        assertTrue(s.all { it.startsWith("enc_") })
        assertEquals("applyRestored handles exactly the restorable keys", r, SettingsRepository.RESTORE_HANDLED)
        // never restorable: the gates that open automatic processing (B3) and consent (R-15)
        listOf("install_ts", "consent", "stt_consented_engines", "onboarding_done", "folders", "saf_trees").forEach { assertTrue(it in d) }
    }

    @Test
    fun everyTableAndColumnIsClassified() {
        val cols = BackupTestDb.columns(7)
        val known = setOf("recordings") + BackupTables.UNIT_CHILDREN + BackupTables.GLOBAL + BackupTables.EXCLUDED_TABLES.keys
        assertEquals("unclassified tables", emptySet<String>(), cols.keys - known)
        assertEquals("stale tables", emptySet<String>(), known - cols.keys)
        // the entity codec covers every recordings / watch_sources column (property name = column name)
        assertEquals(cols.getValue("recordings").toSet(), BackupRows.RECORDING_COLUMNS.toSet())
        assertEquals(cols.getValue("watch_sources").toSet(), BackupRows.SOURCE_COLUMNS.toSet())
        for ((t, ex) in BackupTables.EXCLUDED_COLUMNS) assertTrue("$t: $ex", cols.getValue(t).containsAll(ex))
        for ((t, ren) in BackupTables.RENAMED_COLUMNS) assertTrue(cols.getValue(t).containsAll(ren.keys))
    }

    @get:Rule val tmp = TemporaryFolder()

    /** Every column of an included table is in the exported row unless it is excluded or renamed. */
    @Test
    fun exportedRowsCarryExactlyTheNonExcludedColumns() {
        val db = BackupTestDb()
        recording(db, 1); children(db, 1)
        val stage = ObjectStaging(tmp.newFolder())
        val ex = BackupExporter(db, stage, { null }, emptyList(), includePhotos = false)
        val unit = BackupFormat.json.decodeFromString(UnitObject.serializer(), BackupFormat.gunzip(stage.file(ex.exportUnit(1)!!.ref.objectSha).inputStream()))
        val cols = BackupTestDb.columns(7)
        fun expected(t: String) = cols.getValue(t).toSet() - BackupTables.EXCLUDED_COLUMNS[t].orEmpty() - BackupTables.RENAMED_COLUMNS[t].orEmpty().keys
        assertEquals(expected("recordings"), unit.recording.keys)
        for (t in BackupTables.UNIT_CHILDREN) unit.children.getValue(t).forEach { assertEquals(t, expected(t), it.keys - "photo") }
        db.close()
    }
}

/** U-2: secrets never reach a backup byte; a note holding a key stops the export. */
class BackupSecretsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun noExportedByteContainsASecret() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }
        val repo = SettingsRepository(store, PlainCipher()) {}
        val gemini = "test-gemini-key-000111"; val router = "test-router-key-000222"; val token = "test-bridge-token-000333"
        val url = "https://pc.example.com"
        repo.setGeminiApiKey(gemini)
        repo.setMaiKey(io.github.stopthinkingman.kirok.network.stt.MaiProvider.OPENROUTER, router, "")
        repo.setBridge(url, token)
        repo.setBackupKey("test-backup-key-000444")
        repo.setWifiOnly(true)
        repo.setConsent(true)
        val s = repo.current()
        val exported = repo.exportRestorable()
        assertEquals(emptySet<String>(), exported.keys - BackupSettingsPolicy.RESTORABLE)
        assertTrue("v31_wifi_only" in exported)
        val db = BackupTestDb()
        recording(db, 1, note = "평범한 메모"); children(db, 1)
        val stage = ObjectStaging(tmp.newFolder())
        val secrets = BackupSettingsPolicy.secretsOf(s)
        assertEquals(5, secrets.size)
        val ex = BackupExporter(db, stage, { null }, secrets, includePhotos = false)
        BackupSnapshots.exportAll(ex, exported)
        val files = stage.dir.listFiles()!!.filter { it.isFile }
        assertTrue(files.size >= 2)
        for (f in files) {
            val text = runCatching { GZIPInputStream(f.inputStream()).readBytes() }.getOrElse { f.readBytes() }.decodeToString() + f.readBytes().decodeToString()
            for (secret in secrets + listOf("enc:")) assertFalse("${f.name} leaks", text.contains(secret))
            for (k in BackupSettingsPolicy.SECRET + BackupSettingsPolicy.DEVICE) assertFalse("${f.name} has key $k", text.contains("\"$k\""))
        }
        // 2nd line of defence: the same key typed into a note aborts the export
        db.exec("UPDATE recordings SET userNote = ? WHERE id = 1", listOf("토큰 $token"))
        val again = runCatching { BackupSnapshots.exportAll(BackupExporter(db, ObjectStaging(tmp.newFolder()), { null }, secrets, false), exported) }
        assertTrue(again.exceptionOrNull() is io.github.stopthinkingman.kirok.data.backup.BackupException.SecretLeak)
        // JSON-escaped form is caught too
        assertTrue(BackupSettingsPolicy.leaks("{\"n\":\"a\\\"b-secret-x\"}", listOf("a\"b-secret-x")))
        db.close()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        Unit
    }
}
