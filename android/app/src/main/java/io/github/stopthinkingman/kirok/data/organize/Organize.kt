package io.github.stopthinkingman.kirok.data.organize

import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.CollectionEntity
import io.github.stopthinkingman.kirok.data.db.RecordingListItem
import io.github.stopthinkingman.kirok.data.db.Tags
import io.github.stopthinkingman.kirok.data.search.SearchIndexer

/** Home sort menu (§6.8). "고정됨" and "조치 필요" stay on top regardless. */
enum class RecordingSort(val labelKo: String) {
    NEWEST("최신순"), OLDEST("오래된순"), LONGEST("긴 순"), TITLE("제목순");

    /** Only the newest/oldest orders keep the date headers. */
    val dateGroups: Boolean get() = this == NEWEST || this == OLDEST

    fun comparator(recordedMs: (RecordingListItem) -> Long): Comparator<RecordingListItem> = when (this) {
        NEWEST -> compareByDescending<RecordingListItem> { recordedMs(it) }.thenByDescending { it.id }
        OLDEST -> compareBy<RecordingListItem> { recordedMs(it) }.thenBy { it.id }
        LONGEST -> compareByDescending<RecordingListItem> { it.durationMs }.thenByDescending { recordedMs(it) }
        TITLE -> compareBy<RecordingListItem, String>(java.text.Collator.getInstance(java.util.Locale.KOREAN)) { (it.title ?: it.displayName).trim() }.thenByDescending { recordedMs(it) }
    }

    companion object {
        fun of(name: String?) = entries.firstOrNull { it.name == name } ?: NEWEST
    }
}

/** Home collection filter: everything, one collection, or "미분류". */
sealed interface CollectionFilter {
    data object All : CollectionFilter
    data object Unfiled : CollectionFilter
    data class Of(val id: Long) : CollectionFilter

    fun matches(r: RecordingListItem): Boolean = when (this) {
        All -> true
        Unfiled -> r.collectionId == null
        is Of -> r.collectionId == id
    }
}

/**
 * Tag management on the newline `recordings.tags` strings (§6.8: no separate table). Every result goes through
 * [Tags.encode], so duplicates collapse and the 10-tag cap holds after a merge.
 */
object TagOps {
    fun counts(tagStrings: List<String?>): List<Pair<String, Int>> =
        tagStrings.flatMap { Tags.parse(it) }.groupingBy { it }.eachCount().entries
            .sortedWith(compareBy({ -it.value }, { it.key })).map { it.key to it.value }

    /** Rename or merge: every tag in [from] becomes [to] (merge = several sources into one target). */
    fun merge(tags: String?, from: Set<String>, to: String): String? {
        val list = Tags.parse(tags)
        if (list.none { it in from }) return tags
        val target = to.trim().removePrefix("#")
        return Tags.encode(list.map { if (it in from) target else it }.filter { it.isNotBlank() })
    }

    fun rename(tags: String?, from: String, to: String): String? = merge(tags, setOf(from), to)

    fun delete(tags: String?, tag: String): String? = Tags.parse(tags).let { l -> if (tag !in l) tags else Tags.encode(l - tag) }
}

class OrganizeStore(private val db: AppDatabase, private val clock: () -> Long = System::currentTimeMillis) {
    private val index = SearchIndexer(db)
    fun collections() = db.collections().observeAll()

    suspend fun createCollection(name: String, color: String? = null): Long? {
        val n = name.trim().take(MAX_COLLECTION_NAME).ifEmpty { return null }
        val sort = db.collections().all().maxOfOrNull { it.sortOrder }?.plus(1) ?: 0
        return db.collections().insert(CollectionEntity(name = n, color = color, sortOrder = sort, createdAtMs = clock()))
    }

    suspend fun renameCollection(id: Long, name: String) {
        val n = name.trim().take(MAX_COLLECTION_NAME).ifEmpty { return }
        db.collections().get(id)?.let { db.collections().update(it.copy(name = n)) }
    }

    /** Recordings are never deleted: they go back to "미분류"; folders stop pointing at it. */
    suspend fun deleteCollection(id: Long) = db.withTransaction {
        db.collections().unassignAll(id)
        db.collections().clearSourceDefaults(id)
        db.collections().delete(id)
    }

    suspend fun move(ids: Collection<Long>, collectionId: Long?) {
        if (ids.isEmpty()) return
        db.collections().move(ids.toList(), collectionId, clock())
    }

    /** Applies a tag rewrite to every live recording in one transaction; returns the number of recordings changed. */
    suspend fun rewriteTags(f: (String?) -> String?): Int = db.withTransaction {
        var n = 0
        for (head in db.recordings().withTags()) {
            val next = f(head.tags)
            if (next != head.tags) {
                val r = db.recordings().get(head.id) ?: continue
                db.recordings().update(r.copy(tags = next, updatedAtMs = clock()))
                index.refresh(r.id)
                n++
            }
        }
        n
    }

    suspend fun renameTag(from: String, to: String) = rewriteTags { TagOps.rename(it, from, to) }
    suspend fun mergeTags(from: Set<String>, to: String) = rewriteTags { TagOps.merge(it, from, to) }
    suspend fun deleteTag(tag: String) = rewriteTags { TagOps.delete(it, tag) }

    companion object {
        const val MAX_COLLECTION_NAME = 30
    }
}
