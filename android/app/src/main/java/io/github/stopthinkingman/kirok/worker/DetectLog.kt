package io.github.stopthinkingman.kirok.worker

import java.io.File

/** What made the app look when it found a recording. */
enum class ScanVia(val wire: String, val labelKo: String) {
    SIGNAL("signal", "신호"),
    PERIODIC("periodic", "주기"),
    APP_OPEN("open", "앱 열기"),
    RECHECK("recheck", "재확인");

    companion object {
        fun of(wire: String?): ScanVia? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * How each recording was found: one tiny file per recording, named by its id and gone with it. Two times and the way,
 * nothing that says which recording it is. Not part of a backup.
 */
class DetectLog(private val dir: File) {
    /** [fileMs]: when the file was finished, as far as the device knows. */
    data class Entry(val id: Long, val fileMs: Long, val foundMs: Long, val via: ScanVia)

    fun put(e: Entry) {
        runCatching {
            dir.mkdirs()
            File(dir, e.id.toString()).writeText("${e.fileMs} ${e.foundMs} ${e.via.wire}")
            ids().sortedDescending().drop(KEEP).forEach(::delete)
        }
    }

    fun delete(id: Long) { File(dir, id.toString()).delete() }

    fun ids(): Set<Long> = dir.list()?.mapNotNull { it.toLongOrNull() }?.toSet().orEmpty()

    /** The newest first. */
    fun recent(limit: Int = SHOWN): List<Entry> =
        ids().mapNotNull(::read).sortedWith(compareByDescending<Entry> { it.foundMs }.thenByDescending { it.id }).take(limit)

    private fun read(id: Long): Entry? = runCatching {
        val (file, found, via) = File(dir, id.toString()).readText().trim().split(' ')
        Entry(id, file.toLong(), found.toLong(), ScanVia.of(via)!!)
    }.getOrNull()

    companion object {
        const val DIR = "detect-log"
        const val SHOWN = 20
        const val KEEP = 100
    }
}
