package io.github.stopthinkingman.kirok.worker

/**
 * Breadth-first walk of a SAF tree with hard limits (V3_PLAUD_PLAN.md §3.3, §9.3): depth 5, 5000 documents per scan,
 * and a provider that takes more than 10 s for one folder stops the walk. Hidden folders (".x") and `Android` are
 * skipped. Pure: the provider is behind [Lister].
 */
object SafWalker {
    data class Doc(val docId: String, val name: String, val mime: String?, val sizeBytes: Long, val modifiedMs: Long, val isDir: Boolean)

    fun interface Lister {
        /** Children of [docId]; may throw (revoked permission, provider error). */
        fun children(docId: String): List<Doc>
    }

    data class Result(val files: List<Doc>, val truncated: Boolean, val error: Throwable? = null)

    const val MAX_DEPTH = 5
    const val MAX_DOCS = 5000
    const val FOLDER_TIMEOUT_MS = 10_000L
    const val DIR_MIME = "vnd.android.document/directory"

    private val AUDIO_EXT = setOf("m4a", "mp3", "wav", "aac", "amr", "ogg", "opus", "flac", "3gp")

    fun isAudio(name: String, mime: String?): Boolean {
        val m = mime?.lowercase()
        if (m != null && (m.startsWith("audio/") || m == "application/ogg")) return true
        return name.substringAfterLast('.', "").lowercase() in AUDIO_EXT
    }

    fun walk(rootDocId: String, recursive: Boolean, lister: Lister, clock: () -> Long = System::currentTimeMillis): Result {
        val files = mutableListOf<Doc>()
        var seen = 0
        val queue = ArrayDeque(listOf(rootDocId to 0))
        while (queue.isNotEmpty()) {
            val (dir, depth) = queue.removeFirst()
            val started = clock()
            val children = try {
                lister.children(dir)
            } catch (e: Exception) {
                return Result(files, truncated = true, error = e)
            }
            if (clock() - started > FOLDER_TIMEOUT_MS) return Result(files, truncated = true)
            for (c in children) {
                if (++seen > MAX_DOCS) return Result(files, truncated = true)
                if (c.isDir) {
                    if (!recursive || depth + 1 > MAX_DEPTH) continue
                    if (c.name.startsWith(".") || c.name.equals("Android", ignoreCase = true)) continue
                    queue.addLast(c.docId to depth + 1)
                } else if (isAudio(c.name, c.mime)) {
                    files += c
                }
            }
        }
        return Result(files, truncated = false)
    }
}
