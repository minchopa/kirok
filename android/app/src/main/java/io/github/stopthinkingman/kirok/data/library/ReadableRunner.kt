package io.github.stopthinkingman.kirok.data.library

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.BackupRunner
import io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy
import io.github.stopthinkingman.kirok.data.backup.DriveBackup
import io.github.stopthinkingman.kirok.data.backup.RoomBackupSql
import io.github.stopthinkingman.kirok.data.budget.UploadDecision
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.bridge.LibraryClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveClient
import io.github.stopthinkingman.kirok.util.NetworkGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

/** What the readable files and the web library share on the phone, and the readable files themselves (WEB_LIBRARY_PLAN §7). */
class ReadableRunner(private val context: Context, private val graph: AppGraph) {
    enum class Where { PC, DRIVE, FOLDER }

    /** Never a failure of the backup before it. */
    enum class Outcome { OFF, DONE, LEFT, HELD, FAILED }

    private val dir get() = File(context.filesDir, "library")
    private val sql by lazy { RoomBackupSql(graph.db) }
    val trash by lazy { WebTrash(sql, File(dir, "web-trash.json")) }
    val viewer: ViewerFiles by lazy {
        fun text(name: String) = context.assets.open("viewer/$name").use { it.readBytes().decodeToString() }
        ViewerFiles(text("index.html"), text("viewer.js"), text("viewer.css"))
    }

    suspend fun deviceId(): String = graph.settings.ensureBackupDeviceId(BackupRunner::newDeviceId)

    fun scan(s: AppSettings, deviceId: String) =
        LibraryScan(sql, deviceId, s.noSinkIds.mapNotNull { it.toLongOrNull() }.toSet(), trash.ids(), BackupSettingsPolicy.secretsOf(s))

    private suspend fun plan(goesOn: suspend () -> Boolean): ReadableSet.Plan? = PLAN.withLock {
        val s = graph.settings.current()
        ReadableSet(scan(s, deviceId()), viewer, File(dir, "readable.json")).plan(goesOn)
    }

    private fun on(where: Where, s: AppSettings, manual: Boolean) = when (where) {
        Where.PC -> s.pcBackupActive && s.bridgeCapabilities.readable && s.readablePcOn
        Where.DRIVE -> s.gdriveConnected && (manual || s.gdriveEnabled) && s.readableDriveOn
        Where.FOLDER -> s.backupSafTree != null && s.readableFolderOn
    }

    private suspend fun allowed(bytes: Long): Boolean {
        val s = graph.settings.current()
        return UploadPolicy.decide(bytes, NetworkGate.route(context), s.cellularLimitBytes, s.wifiOnly) is UploadDecision.Allowed
    }

    private suspend fun store(where: Where, s: AppSettings): ReadableStore = when (where) {
        Where.PC -> PcReadable(LibraryClient(graph.backup.client(s), deviceId()), ::allowed)
        Where.DRIVE -> DriveClient(graph.http, graph.driveAuth, gate = graph.sendGate).let { drive ->
            DriveReadable(drive, deviceId(), Build.MODEL.orEmpty().take(64), File(context.cacheDir, "readable.part"), {
                DriveBackup.liveRoot(drive, graph.settings.current().gdriveFolderId).also { graph.settings.setGdriveFolderId(it) }
            }, ::allowed)
        }
        Where.FOLDER -> (s.backupSafTree ?: throw BackupException.FolderLost()).let { FolderReadable(SafDocs(context, Uri.parse(it)), it, File(dir, "folder.json")) }
    }

    /** After a backup that went well. Nothing but a stop gets out of here. */
    suspend fun run(where: Where, manual: Boolean = false, deadlineMs: Long = Long.MAX_VALUE): Outcome = withContext(Dispatchers.IO) {
        val goesOn: suspend () -> Boolean = {
            System.currentTimeMillis() < deadlineMs && graph.settings.current().let { !it.restoreInProgress && on(where, it, manual) }
        }
        guarded {
            val s = graph.settings.current()
            if (s.restoreInProgress || !on(where, s, manual)) return@guarded Outcome.OFF
            LOCKS.getValue(where).withLock {
                val plan = plan(goesOn) ?: return@withLock Outcome.LEFT
                val r = ReadableSync.run(plan, store(where, s), goesOn)
                when {
                    r.held -> Outcome.HELD
                    r.left -> Outcome.LEFT
                    r.failed > 0 -> Outcome.FAILED
                    else -> Outcome.DONE
                }
            }
        }
    }

    /** Deletes the files this app made there. */
    suspend fun clear(where: Where) = withContext(Dispatchers.IO) {
        LOCKS.getValue(where).withLock { ReadableSync.clear(store(where, graph.settings.current())) }
    }

    /** Null: a restore is running. */
    suspend fun zip(out: OutputStream): Int = withContext(Dispatchers.IO) {
        val plan = plan { !graph.settings.current().restoreInProgress } ?: throw BackupException.Busy()
        ReadableZip.write(plan, out)
    }

    companion object {
        private val PLAN = Mutex()
        private val LOCKS = Where.entries.associateWith { Mutex() }

        /** Whatever goes wrong with these files, the backup before them stays done. */
        internal inline fun guarded(block: () -> Outcome): Outcome = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Outcome.FAILED
        } catch (_: OutOfMemoryError) {
            Outcome.FAILED
        }
    }
}

/** The documents of a folder the user picked. */
private class SafDocs(context: Context, private val tree: Uri) : FolderDocs {
    private val resolver = context.contentResolver
    private val root = DocumentsContract.getTreeDocumentId(tree)
    private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    override fun children(dir: String?): Map<String, String> = resolver.query(
        DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir ?: root),
        arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null,
    )?.use { c -> buildMap { while (c.moveToNext()) put(c.getString(1).orEmpty(), c.getString(0)) } } ?: throw BackupException.FolderLost()

    override fun createDir(name: String) = create(root, DocumentsContract.Document.MIME_TYPE_DIR, name)
    // The type of a .md is not known to every provider, which would add an ending of its own.
    override fun create(dir: String, name: String) = create(dir, "application/octet-stream", name)
    private fun create(dir: String, type: String, name: String) =
        DocumentsContract.getDocumentId(DocumentsContract.createDocument(resolver, uri(dir), type, name) ?: throw BackupException.FolderLost())

    override fun read(id: String) = resolver.openInputStream(uri(id)) ?: throw BackupException.FolderLost()
    override fun write(id: String, bytes: ByteArray) = (resolver.openOutputStream(uri(id), "wt") ?: throw BackupException.FolderLost()).use { it.write(bytes) }
    override fun delete(id: String) { DocumentsContract.deleteDocument(resolver, uri(id)) }
}
