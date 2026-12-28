package io.github.stopthinkingman.kirok.data.library

import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.DriveBackup
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.LibraryClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import io.github.stopthinkingman.kirok.network.gdrive.DriveStore
import io.github.stopthinkingman.kirok.network.gdrive.UploadMeta
import io.github.stopthinkingman.kirok.network.gdrive.UploadOutcome
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** `readable.dir` of the PC bridge. */
class PcReadable(private val client: LibraryClient, private val allow: suspend (Long) -> Boolean) : ReadableStore {
    override suspend fun list() = client.readable()
    override suspend fun put(name: String, bytes: ByteArray, sha: String) = client.putReadable(name, bytes, sha)
    override suspend fun delete(name: String) = client.deleteReadable(name)
    override suspend fun allowed(bytes: Long) = allow(bytes)
    override fun refused(e: Exception) = e is BridgeException.Api && e.httpCode in setOf(400, 409, 413, 422)
}

/**
 * "읽기용" inside "Kirok 백업". Only files with this app's mark of this device, directly in the live folder, are seen; each
 * device has a folder of its own, as each has an `index.html`. A changed file keeps its id, so links to it stay.
 */
class DriveReadable(
    private val drive: DriveStore,
    private val deviceId: String,
    private val deviceName: String,
    private val temp: File,
    private val root: suspend () -> String,
    private val allow: suspend (Long) -> Boolean = { true },
) : ReadableStore {
    private var folder: String? = null
    private val ids = HashMap<String, String>()

    override suspend fun list(): Map<String, String> {
        ids.clear()
        val folders = folders()
        // Without a live root nothing is there that counts; it is made with the first file.
        val parent = folders.firstOrNull { it.second }?.first ?: return emptyMap()
        folder = parent
        val out = LinkedHashMap<String, String>()
        for (f in drive.list("$FILE_Q and ${has(DriveBackup.APP_DEVICE, deviceId)}")) {
            if (f.trashed || parent !in f.parents || f.appProperties[DriveBackup.APP_KIND] != KIND_FILE || f.appProperties[DriveBackup.APP_DEVICE] != deviceId) continue
            // An upload whose answer was lost was sent again.
            if (f.name in out) { drive.delete(f.id); continue }
            out[f.name] = f.appProperties[DriveBackup.APP_SHA].orEmpty()
            ids[f.name] = f.id
        }
        return out
    }

    /** Folder → is it the one of this device, in the live root? */
    private suspend fun folders(): List<Pair<String, Boolean>> {
        val root = root()
        return drive.list(FOLDER_Q).filter { !it.trashed && root in it.parents }.map { it.id to (it.appProperties[DriveBackup.APP_DEVICE] == deviceId) }
    }

    private suspend fun ensureFolder(): String = folder ?: run {
        val name = if (folders().isEmpty()) FOLDER_NAME else "$FOLDER_NAME (${ReadableNames.clean(deviceName).ifEmpty { deviceId.take(8) }})"
        drive.createFolder(name, root(), mapOf(DriveBackup.APP_KIND to KIND_FOLDER, DriveBackup.APP_DEVICE to deviceId)).also { folder = it }
    }

    override suspend fun put(name: String, bytes: ByteArray, sha: String) {
        val meta = UploadMeta(
            name, listOf(ensureFolder()), mapOf(DriveBackup.APP_KIND to KIND_FILE, DriveBackup.APP_DEVICE to deviceId, DriveBackup.APP_SHA to sha),
            if (name.endsWith(".html")) "text/html" else "text/markdown",
        )
        temp.parentFile?.mkdirs()
        try {
            temp.writeBytes(bytes)
            val session = ids[name]?.let { id ->
                try { drive.startUpdate(id, meta.copy(parents = null), temp.length()) } catch (e: DriveException.Api) { if (e.httpCode == 404) null else throw e }
            } ?: drive.startUpload(meta, temp.length())
            val done = drive.uploadFrom(session, temp) as? UploadOutcome.Done ?: throw DriveException.Protocol("readable_upload")
            if (done.fileId.isNotEmpty()) ids[name] = done.fileId
        } finally {
            temp.delete()
        }
    }

    override suspend fun delete(name: String) { ids.remove(name)?.let { drive.delete(it) } }
    override suspend fun allowed(bytes: Long) = allow(bytes)

    companion object {
        const val FOLDER_NAME = "읽기용"
        const val KIND_FOLDER = "readable-root"
        const val KIND_FILE = "readable"
        private fun has(key: String, value: String) = "appProperties has { key='$key' and value='$value' }"
        val FOLDER_Q = "${has(DriveBackup.APP_KIND, KIND_FOLDER)} and trashed = false"
        val FILE_Q = "${has(DriveBackup.APP_KIND, KIND_FILE)} and trashed = false"
    }
}

/** What [FolderReadable] needs of a folder. Ids are those of the provider; many are just the path. */
interface FolderDocs {
    /** Name → id. Null: the folder the user picked. */
    fun children(dir: String?): Map<String, String>
    fun createDir(name: String): String
    fun create(dir: String, name: String): String
    fun read(id: String): InputStream
    fun write(id: String, bytes: ByteArray)
    fun delete(id: String)
}

/**
 * "Kirok 읽기용" in the folder of the folder backup. The folder is the user's: a file there is written over or deleted only
 * when it is noted in [state] and still holds what this app wrote. The id alone does not say so, as another file at the same
 * path can have the same one.
 */
class FolderReadable(private val docs: FolderDocs, private val tree: String, private val state: File) : ReadableStore {
    /** [half]: being written; what is there then is the beginning of [part]. */
    @Serializable private data class Wrote(val sha: String, val id: String, val half: Boolean = false)
    @Serializable private data class Stored(val tree: String = "", val files: Map<String, Wrote> = emptyMap())
    private class Foreign : IOException("another file has this name")

    private val part = File(state.parentFile, state.name + ".part")
    private var folder: String? = null
    private var stored = runCatching { LibraryJson.decodeFromString(Stored.serializer(), state.readText()) }.getOrNull()?.takeIf { it.tree == tree } ?: Stored(tree)
    /** Everything in the folder: name → document id. */
    private var there: Map<String, String> = emptyMap()

    override suspend fun list(): Map<String, String> {
        val id = docs.children(null)[ReadableZip.DIR] ?: return emptyMap()
        folder = id
        there = docs.children(id)
        return stored.files.filter { (name, f) -> name in there && (f.half || there[name] == f.id) }.mapValues { if (it.value.half) "" else it.value.sha }
    }

    private fun ours(name: String): Boolean {
        val f = stored.files[name] ?: return false
        val id = there[name] ?: return false
        return when {
            f.half -> (f.id.isEmpty() || f.id == id) && part.isFile && docs.read(id).use { startsLike(it) }
            else -> f.id == id && docs.read(id).use(BackupFormat::sha256) == f.sha
        }
    }

    private fun startsLike(input: InputStream): Boolean = part.inputStream().buffered().use { whole ->
        input.buffered().let { i -> generateSequence { i.read() }.takeWhile { it >= 0 }.all { it == whole.read() } }
    }

    override suspend fun put(name: String, bytes: ByteArray, sha: String) {
        val old = there[name]
        if (old != null && !ours(name)) throw Foreign()
        val dir = folder ?: docs.createDir(ReadableZip.DIR).also { folder = it }
        // Noted first, so that a file cut short is known as ours and written again.
        part.parentFile?.mkdirs()
        part.writeBytes(bytes)
        note(stored.files + (name to Wrote(sha, old.orEmpty(), half = true)))
        val id = old ?: docs.create(dir, name)
        there = there + (name to id)
        docs.write(id, bytes)
        note(stored.files + (name to Wrote(sha, id)))
        part.delete()
    }

    override suspend fun delete(name: String) {
        // Changed or replaced by the user: it stays, and is no longer ours.
        if (ours(name)) { docs.delete(there.getValue(name)); there = there - name }
        note(stored.files - name)
    }

    override fun refused(e: Exception) = e is Foreign

    private fun note(files: Map<String, Wrote>) {
        stored = stored.copy(files = files)
        AtomicText.write(state, LibraryJson.encodeToString(Stored.serializer(), stored))
    }
}

object ReadableZip {
    const val DIR = "Kirok 읽기용"

    /** All of them in one file. Returns the number of recordings. */
    fun write(plan: ReadableSet.Plan, out: OutputStream): Int {
        var n = 0
        ZipOutputStream(out.buffered()).use { zip ->
            for (e in plan.all) {
                val bytes = e.make() ?: throw java.io.IOException("unreadable")
                zip.putNextEntry(ZipEntry("$DIR/${e.name}"))
                zip.write(bytes)
                zip.closeEntry()
                if (e.name.endsWith(".md")) n++
            }
        }
        return n
    }
}
