package io.github.stopthinkingman.kirok.data.folders

import io.github.stopthinkingman.kirok.data.model.RecorderFilenameParser

/**
 * The single place that decides whether a MediaStore folder (`RELATIVE_PATH`) is watched (V2_UX_PLAN §3.4).
 *
 * Rules are folder prefixes. The **longest (most specific) matching rule wins**, so a child switched off under a
 * watched parent (`excluded`) stays off, and a child switched on under an excluded parent is on. On an exact tie
 * the exclusion wins (never bill by accident). Matching is case-insensitive and ignores leading/trailing slashes.
 * SQL `LIKE` in the detector is only a coarse pre-filter; this is the final decision.
 */
object FolderRules {

    fun normalize(f: String): String {
        val t = f.trim().replace('\\', '/').trim('/')
        return if (t.isEmpty()) "" else "$t/"
    }

    private fun key(f: String) = normalize(f).lowercase()

    private fun covers(rule: String, path: String): Boolean {
        val r = key(rule)
        return r.isNotEmpty() && key(path).startsWith(r)
    }

    /** The watched folder rule that governs [relativePath], or null when it is not watched. */
    fun governingFolder(relativePath: String?, watch: List<String>, excluded: List<String>): String? {
        if (relativePath.isNullOrBlank()) return null
        val w = watch.filter { covers(it, relativePath) }.maxByOrNull { key(it).length }
        val x = excluded.filter { covers(it, relativePath) }.maxByOrNull { key(it).length }
        return when {
            w == null -> null
            x != null && key(x).length >= key(w).length -> null
            else -> normalize(w)
        }
    }

    fun isWatched(relativePath: String?, watch: List<String>, excluded: List<String>): Boolean =
        governingFolder(relativePath, watch, excluded) != null

    /** True when [folder] is watched only because a parent rule covers it ("상위 폴더에 포함됨"). */
    fun inheritedFromParent(folder: String, watch: List<String>, excluded: List<String>): Boolean {
        val g = governingFolder(folder, watch, excluded) ?: return false
        return key(g) != key(folder)
    }

    /**
     * Activation time of a governing folder. A missing entry means "since install": that is what existing (v1)
     * users and the two default folders had. Using "now" would silently hold their new recordings; using 0
     * would bill old files.
     */
    fun activeSince(governing: String?, since: Map<String, Long>, installMs: Long): Long {
        if (governing == null) return installMs
        val v = since.entries.firstOrNull { key(it.key) == key(governing) }?.value
        return maxOf(v ?: installMs, installMs)
    }

    data class State(val watch: List<String>, val excluded: List<String>, val since: Map<String, Long>)

    /**
     * Switching a folder on records its activation time (older files are held, not billed) even when
     * a parent takes over after lifting an exclusion. Switching off removes its own rule and, when a
     * parent still covers it, adds an exclusion. Turning a folder off never touches existing recordings.
     */
    fun toggle(state: State, folder: String, on: Boolean, nowMs: Long): State {
        val f = normalize(folder)
        if (f.isEmpty()) return state
        val watch = state.watch.map(::normalize).filter { it.isNotEmpty() }.toMutableList()
        val excluded = state.excluded.map(::normalize).filter { it.isNotEmpty() }.toMutableList()
        val since = state.since.mapKeys { normalize(it.key) }.toMutableMap()
        val wasExcluded = excluded.removeAll { key(it) == key(f) }
        if (on) {
            if (wasExcluded || !isWatched(f, watch, excluded)) {
                watch += f
                since[f] = nowMs
            }
        } else {
            val removed = watch.removeAll { key(it) == key(f) }
            if (removed) since.keys.removeAll { key(it) == key(f) }
            if (isWatched(f, watch, excluded)) excluded += f
        }
        return State(watch.distinctBy(::key), excluded.distinctBy(::key), since)
    }

    // ---- "녹음 폴더" vs "기타 오디오 폴더" (§3.3)

    /** Shared with the device index classifier (v3.1 §2.4): one list. */
    internal val NON_RECORDING_ROOTS = setOf(
        "music", "download", "downloads", "ringtones", "notifications", "alarms", "podcasts", "audiobooks",
        "android", "documents", "movies", "dcim", "pictures",
    )

    /**
     * A folder holds recordings when its path starts with `Recordings/`, or most of its files are flagged
     * `IS_RECORDING`, or most file names look like Galaxy recorder names. Music, downloads, ringtones… are
     * "other audio": enabling them needs an explicit cost warning.
     */
    fun isRecordingFolder(relativePath: String, total: Int, isRecordingCount: Int, recorderNameCount: Int): Boolean {
        val segs = normalize(relativePath).lowercase().trim('/').split('/')
        if (segs.firstOrNull() == "recordings") return true
        if (total > 0 && isRecordingCount * 2 > total) return true
        if (total > 0 && recorderNameCount * 2 > total && segs.firstOrNull() !in NON_RECORDING_ROOTS) return true
        return false
    }

    fun looksLikeRecorderName(displayName: String): Boolean {
        val p = RecorderFilenameParser.parse(displayName)
        return p.counterpart != null || p.recordedAt != null || p.index != null
    }

    /** Last path segment as a card title ("Recordings/Voice Recorder/" → "Voice Recorder"). */
    fun displayName(folder: String): String = normalize(folder).trim('/').substringAfterLast('/').ifEmpty { folder }
}
