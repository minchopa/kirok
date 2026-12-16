package io.github.stopthinkingman.kirok.data.imports

import io.github.stopthinkingman.kirok.data.backup.RestoredAudio
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecorderFilenameParser
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.util.MediaUris

/**
 * Commits one confirmed import item (§6.11, I6: the user saw length and cost and tapped). Pure over [Port] so the
 * de-duplication order (URI → location → SHA → DB trigger, N3) and the tombstone rule (N4) are JVM-tested.
 * [queue] = "전사 시작"; otherwise "목록에만 추가" (SKIPPED, processable later).
 */
class ImportCommitter(private val port: Port) {
    interface Port {
        suspend fun findByUri(uri: String): RecordingEntity?
        suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long): RecordingEntity?
        suspend fun findBySha(sha: String): RecordingEntity?
        fun takePermission(uri: String)
        fun hash(uri: String): String
        /** <= 0 when the DB trigger refused a second live row with the same SHA (DbGuards). */
        suspend fun insert(e: RecordingEntity): Long
        suspend fun transition(id: Long, to: RecordingState, reason: String?)
        fun enqueueTranscribe()
        /** Deletes our private share copy at [key] (only ever called for copies). */
        fun dropCopy(key: String)
        /** Repoints a tombstone to the file the user just handed us; false when that failed. */
        suspend fun repoint(id: Long, key: String): Boolean
        suspend fun revive(e: RecordingEntity): Long
    }

    /** [enqueue] = false: the caller wakes the queue once for a whole batch (a 200-file start is one pass, not 200). */
    suspend fun commit(
        item: ImportItem, queue: Boolean, template: RecordingType?, nowMs: Long = System.currentTimeMillis(), enqueue: Boolean = true,
    ): Long {
        val key = if (item.isCopy) item.uri else MediaUris.canonical(item.uri)
        (port.findByUri(key) ?: location(item) ?: item.sha256?.let { port.findBySha(it) })
            ?.let { return attachExisting(it, item, key, queue) }
        if (!item.isCopy) port.takePermission(item.uri)
        val sha = item.sha256 ?: port.hash(item.uri)
        port.findBySha(sha)?.let { return attachExisting(it, item, key, queue) }
        val id = port.insert(newRow(item, key, sha, template, nowMs))
        if (id <= 0) return port.findBySha(sha)?.let { attachExisting(it, item, key, queue) } ?: id // same audio stored meanwhile
        if (queue) {
            port.transition(id, RecordingState.QUEUED, null)
            if (enqueue) port.enqueueTranscribe()
        } else {
            port.transition(id, RecordingState.SKIPPED, LIST_ONLY_REASON)
        }
        return id
    }

    private suspend fun location(item: ImportItem): RecordingEntity? {
        val rel = item.relativePath ?: return null
        val vol = item.volume ?: return null
        return port.findByLocation(vol, rel, item.name, item.sizeBytes)
    }

    /**
     * A live match is just returned (our fresh copy is dropped). A deleted one is revived only on "전사 시작" and only
     * when the item allows it ([ImportItem.reviveApproved] != false), repointed first to the file just handed to us.
     *
     * Red-team 2/3 P1: the revived row is uploaded from [key], so the file at [key] is re-read right here (never a SHA
     * staged before the confirmation screen) and must still be the deleted audio. Unreadable, changed, or a repoint that
     * did not stick → nothing is revived and nothing is queued; the row stays as it was.
     */
    private suspend fun attachExisting(existing: RecordingEntity, item: ImportItem, key: String, queue: Boolean): Long {
        val dropCopy = { if (item.isCopy && existing.mediaUri != key) port.dropCopy(key) }
        // v0.4.0 B4/B5: a restored row waiting for its audio is connected to this file only when the file, read now,
        // is exactly that audio. Nothing is queued (the row keeps its restored state) and nothing new is created.
        if (existing.deletedAtMs == null && RestoredAudio.isPlaceholder(existing)) {
            val current = runCatching { port.hash(item.uri) }.getOrNull()
            if (current != null && current == existing.audioSha256) {
                if (!item.isCopy) port.takePermission(item.uri)
                if (port.repoint(existing.id, key)) return existing.id
            }
            dropCopy(); return existing.id
        }
        if (existing.deletedAtMs == null || !mayRevive(item, queue)) { dropCopy(); return existing.id }
        if (!item.isCopy) port.takePermission(item.uri)
        val current = runCatching { port.hash(item.uri) }.getOrNull()
        val holder = current?.let { port.findBySha(it) }
        val unchanged = item.sha256 == null || item.sha256 == current
        if (!unchanged || !contentStillDeleted(existing, current, holder)) { dropCopy(); return holder?.id ?: existing.id }
        if (existing.mediaUri != key && !port.repoint(existing.id, key)) { dropCopy(); return existing.id }
        // Revive exactly the verified row now pointing at the verified file; anything else = no revive.
        val target = port.findByUri(key)?.takeIf { it.id == existing.id && it.deletedAtMs != null }
            ?: run { dropCopy(); return existing.id }
        return port.revive(target)
    }

    companion object {
        const val LIST_ONLY_REASON = "목록에만 추가함 · 눌러서 처리"

        fun mayRevive(item: ImportItem, queue: Boolean) = queue && item.reviveApproved != false

        /**
         * Whether reviving [tombstone] re-transcribes the audio that was deleted (and nothing else). [currentSha] = SHA of
         * the file now at that place (null = unreadable → no); [shaHolder] = the row already holding that SHA, if any.
         */
        fun contentStillDeleted(tombstone: RecordingEntity, currentSha: String?, shaHolder: RecordingEntity?): Boolean {
            if (currentSha == null) return false
            tombstone.audioSha256?.let { return it == currentSha }
            // Legacy row without a SHA: allowed only when no other recording already has this audio.
            return shaHolder == null || shaHolder.id == tombstone.id
        }

        /** Always explicit (autoEligible = false, I6). Path-aware call detection; real file times when known. */
        fun newRow(item: ImportItem, key: String, sha: String, template: RecordingType?, nowMs: Long): RecordingEntity {
            val parsed = RecorderFilenameParser.parse(item.name, item.relativePath)
            return RecordingEntity(
                mediaUri = key,
                autoEligible = false,
                displayName = item.name,
                mimeType = item.mimeType,
                source = if (parsed.source == RecordingSource.CALL) RecordingSource.CALL else RecordingSource.IMPORTED,
                sizeBytes = item.sizeBytes,
                durationMs = item.durationMs,
                dateAddedSec = item.dateAddedSec ?: (nowMs / 1000),
                relativePath = item.relativePath,
                volume = item.volume,
                recordedAtMs = item.recordedAtMs,
                audioSha256 = sha,
                counterpart = parsed.counterpart,
                summaryTemplate = template ?: RecordingType.AUTO,
                state = RecordingState.DETECTED,
            )
        }
    }
}
