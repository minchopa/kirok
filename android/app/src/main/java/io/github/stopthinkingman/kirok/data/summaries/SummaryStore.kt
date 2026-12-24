package io.github.stopthinkingman.kirok.data.summaries

import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity
import io.github.stopthinkingman.kirok.data.diarize.EvidenceShift
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingStateMachine
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

class TooManySummaries : IllegalStateException("녹음당 요약은 최대 ${SummaryEntity.MAX_PER_RECORDING}개입니다")

/**
 * Multi-summary storage (V3_PLAUD_PLAN.md §6.1). The primary summary is projected into the v2 columns of
 * `recordings` (summaryJson/Text/FirstLine/todoCount/type/title) in the same transaction, so home cards, FTS and
 * notifications keep working unchanged. A re-generation keeps the previous result until the new one succeeds.
 */
class SummaryStore(private val db: AppDatabase, private val clock: () -> Long = System::currentTimeMillis) {
    private val dao get() = db.summaries()
    private val index = SearchIndexer(db)
    private val json = Json { ignoreUnknownKeys = true }
    private val setSer = SetSerializer(String.serializer())

    fun observe(recordingId: Long) = dao.observeFor(recordingId)
    suspend fun list(recordingId: Long) = dao.listFor(recordingId)
    suspend fun get(id: Long) = dao.get(id)
    suspend fun pending() = dao.inStates(listOf(SummaryEntity.STATE_PENDING))

    fun result(row: SummaryEntity): SummaryResult? =
        row.resultJson?.let { runCatching { json.decodeFromString(SummaryResult.serializer(), it) }.getOrNull() }

    /**
     * Requests a summary for (recording, template): a new row, or the existing one back to PENDING (its last result
     * stays visible). The row becomes primary if the recording has none.
     */
    suspend fun request(
        recordingId: Long, choice: SummaryPlanner.Choice, provider: String?, includeMindmap: Boolean?,
    ): SummaryEntity = db.withTransaction {
        val now = clock()
        val existing = dao.find(recordingId, choice.key)
        if (existing != null) {
            val next = existing.copy(
                state = SummaryEntity.STATE_PENDING, stateReason = null, attempts = 0, requestedProvider = provider,
                includeMindmap = includeMindmap, templateName = choice.name, templateHash = choice.hash, updatedAtMs = now,
            )
            dao.update(next)
            return@withTransaction next
        }
        val all = dao.listFor(recordingId)
        if (all.size >= SummaryEntity.MAX_PER_RECORDING) throw TooManySummaries()
        val row = SummaryEntity(
            recordingId = recordingId, templateKey = choice.key, templateName = choice.name, templateHash = choice.hash,
            type = choice.wire, requestedProvider = provider, includeMindmap = includeMindmap,
            state = SummaryEntity.STATE_PENDING, isPrimary = all.none { it.isPrimary }, createdAtMs = now, updatedAtMs = now,
        )
        row.copy(id = dao.insert(row))
    }

    /**
     * §6.9 automatic extra summary: a non-primary PENDING row created right after transcription (never the primary,
     * even though the primary row does not exist yet). Existing rows and the 8-tab cap are respected; null = skipped.
     */
    suspend fun requestExtra(recordingId: Long, choice: SummaryPlanner.Choice): SummaryEntity? = db.withTransaction {
        if (dao.find(recordingId, choice.key) != null) return@withTransaction null
        if (dao.listFor(recordingId).size >= SummaryEntity.MAX_PER_RECORDING - 1) return@withTransaction null // room for the primary
        val now = clock()
        val row = SummaryEntity(
            recordingId = recordingId, templateKey = choice.key, templateName = choice.name, templateHash = choice.hash,
            type = choice.wire, state = SummaryEntity.STATE_PENDING, isPrimary = false, createdAtMs = now, updatedAtMs = now,
        )
        row.copy(id = dao.insert(row))
    }

    suspend fun markRunning(id: Long, key: String): SummaryEntity? = db.withTransaction {
        val row = dao.get(id) ?: return@withTransaction null
        row.copy(state = SummaryEntity.STATE_RUNNING, idempotencyKey = key, attempts = row.attempts + 1, updatedAtMs = clock())
            .also { dao.update(it) }
    }

    suspend fun setJob(id: Long, jobId: String) = db.withTransaction {
        dao.get(id)?.let { dao.update(it.copy(bridgeJobId = jobId)) }
        Unit
    }

    /** Failure: the previous result is kept; [pending] = retry later (offline / busy) instead of FAILED. */
    suspend fun fail(id: Long, reason: String, pending: Boolean) = db.withTransaction {
        val row = dao.get(id) ?: return@withTransaction
        dao.update(SummaryPlanner.failed(row, reason, pending, clock()))
    }

    /**
     * v3.1 W5 (review P1): a Wi-Fi-only hold caught at the last moment puts the row back exactly as it was before
     * `markRunning` (state, reason, attempts, updatedAtMs — the rate-limit marker and its time survive).
     */
    suspend fun restore(before: SummaryEntity) = db.withTransaction {
        val cur = dao.get(before.id) ?: return@withTransaction
        if (cur.bridgeJobId != before.bridgeJobId) return@withTransaction // something was submitted after all: keep the live state
        dao.update(before)
    }

    /** Process kill / worker stop left RUNNING rows behind. */
    suspend fun resetStale(olderThanMs: Long) = db.withTransaction {
        val now = clock()
        dao.inStates(listOf(SummaryEntity.STATE_RUNNING)).filter { now - it.updatedAtMs > olderThanMs }
            .forEach { dao.update(it.copy(state = SummaryEntity.STATE_PENDING, stateReason = "요약 대기 중")) }
    }

    /**
     * Stores a successful result. In one transaction it re-checks that the recording is alive and the row still
     * exists with the same job (delete races, §6.1); otherwise the result is dropped (returns null, no notification).
     * An `auto` row is renamed to the resolved type (merging into an existing chip of that type). With [primaryFlow]
     * (the recording's own first/explicit summary) the row becomes primary and the recording moves to DONE.
     * [sentStarts]: first word of each utterance that was sent, by number (speakers may have come since).
     */
    suspend fun saveResult(
        id: Long, made: SummaryResult, provider: String?, inputRev: Int, notesHash: String?, primaryFlow: Boolean,
        requested: Map<String, String> = emptyMap(), sentStarts: List<Int>? = null,
    ): RecordingEntity? = db.withTransaction {
        val now = clock()
        val row = dao.get(id) ?: return@withTransaction null
        val rec = db.recordings().get(row.recordingId) ?: return@withTransaction null
        if (rec.deletedAtMs != null) return@withTransaction null
        val r = made.copy(evidence = EvidenceShift.move(made.evidence, sentStarts, rec.transcriptJson))
        var target = row.copy(
            state = SummaryEntity.STATE_DONE, stateReason = null, provider = provider, bridgeJobId = null,
            type = r.type.wire, resultJson = json.encodeToString(SummaryResult.serializer(), r), plainText = r.toPlainText(),
            firstLine = r.firstLine, todoCount = r.todoCount, inputRev = inputRev, inputNotesHash = notesHash, updatedAtMs = now,
            todoStateJson = if (row.resultJson != null && result(row)?.sections() != r.sections()) null else row.todoStateJson,
        )
        val resolvedKey = SummaryPlanner.autoResolvedKey(row.templateKey, r.type)
        if (resolvedKey != null) {
            val other = dao.find(row.recordingId, resolvedKey)
            if (other != null) {
                dao.delete(row.id)
                target = target.copy(id = other.id, templateKey = resolvedKey, templateName = r.type.labelKo, isPrimary = row.isPrimary || other.isPrimary, createdAtMs = other.createdAtMs,
                    // What was ticked off in the chip that stays, while it lists the same things.
                    todoStateJson = if (result(other)?.sections() == r.sections()) other.todoStateJson else target.todoStateJson)
            } else {
                target = target.copy(templateKey = resolvedKey, templateName = r.type.labelKo)
            }
        }
        val makePrimary = primaryFlow || target.isPrimary || dao.primary(row.recordingId) == null
        if (makePrimary) {
            dao.clearPrimary(row.recordingId)
            target = target.copy(isPrimary = true)
        }
        dao.update(target)
        if (!makePrimary) {
            index.refresh(row.recordingId)
            return@withTransaction rec
        }
        if (primaryFlow && requested.isNotEmpty() && rec.transcriptRev == inputRev) {
            val aliases = db.speakerAliases()
            val existing = aliases.list(rec.id)
            val locked = VoiceLabelPolicy.locked(existing)
            val names = requested.entries.associate { it.value to it.key } +
                existing.associate { it.speaker to it.alias }
            val candidates = db.speakerVoices().list(rec.id)
                .filter { it.decision == io.github.stopthinkingman.kirok.voice.VoiceMatcher.DECISION_CANDIDATE && it.matchedProfileId != null }
                .associateBy { it.speaker }
            val profiles = if (candidates.isNotEmpty()) db.voiceProfiles().all().associateBy { it.id } else emptyMap()
            SpeakerLabels.accepted(r.speakerLabels, requested, locked.keys, names).forEach { (id, name) ->
                val sv = candidates[id]
                val candidate = sv?.matchedProfileId?.let { profiles[it] }
                    ?.let { VoiceLabelPolicy.Candidate(it.id, it.name) }
                val decision = VoiceLabelPolicy.decide(name, candidate)
                aliases.upsert(SpeakerAliasEntity(rec.id, id, decision.name, decision.origin, decision.profileId, byApp = true))
                if (decision.promote && sv != null) {
                    db.speakerVoices().setDecision(rec.id, id, io.github.stopthinkingman.kirok.voice.VoiceMatcher.DECISION_AUTO)
                }
            }
        }
        val projected = project(rec, r, now)
        val final = if (primaryFlow && rec.state != RecordingState.DONE && RecordingStateMachine.canTransition(rec.state, RecordingState.DONE)) {
            projected.copy(state = RecordingState.DONE, stateReason = null)
        } else projected
        db.recordings().update(final)
        index.refresh(rec.id)
        final
    }

    private fun project(rec: RecordingEntity, r: SummaryResult?, now: Long): RecordingEntity = rec.copy(
        // A title the user edited survives re-summaries.
        title = if (rec.titleEdited && !rec.title.isNullOrBlank()) rec.title else r?.title ?: rec.title,
        type = r?.type,
        summaryJson = r?.let { json.encodeToString(SummaryResult.serializer(), it) },
        summaryText = r?.toPlainText(),
        summaryFirstLine = r?.firstLine,
        todoCount = r?.todoCount ?: 0,
        bridgeJobId = null,
        updatedAtMs = now,
    )

    /** "대표로 지정": re-projects the recording. */
    suspend fun setPrimary(id: Long) = db.withTransaction {
        val row = dao.get(id) ?: return@withTransaction
        val r = result(row) ?: return@withTransaction
        val rec = db.recordings().get(row.recordingId) ?: return@withTransaction
        dao.clearPrimary(row.recordingId)
        dao.update(row.copy(isPrimary = true))
        db.recordings().update(project(rec, r, clock()))
        index.refresh(row.recordingId)
    }

    /** Deleting the primary promotes the most recent DONE summary; none left → projection cleared, state stays. */
    suspend fun delete(id: Long) = db.withTransaction {
        val row = dao.get(id) ?: return@withTransaction
        dao.delete(id)
        if (!row.isPrimary) {
            index.refresh(row.recordingId)
            return@withTransaction
        }
        val rec = db.recordings().get(row.recordingId) ?: return@withTransaction
        val next = SummaryPlanner.nextPrimary(dao.listFor(row.recordingId))
        if (next != null) {
            dao.update(next.copy(isPrimary = true))
            db.recordings().update(project(rec, result(next), clock()))
        } else {
            db.recordings().update(project(rec, null, clock()))
        }
        index.refresh(row.recordingId)
    }

    // ---- to-do checks (were SharedPreferences "rec-<id>" in v2)
    fun checks(row: SummaryEntity?): Set<String> =
        row?.todoStateJson?.let { runCatching { json.decodeFromString(setSer, it) }.getOrNull() }.orEmpty()

    suspend fun toggleTodo(id: Long, key: String) = db.withTransaction {
        val row = dao.get(id) ?: return@withTransaction
        val cur = checks(row)
        dao.update(row.copy(todoStateJson = json.encodeToString(setSer, if (key in cur) cur - key else cur + key)))
    }

    /** One-shot v2 → v3 move of the to-do checks into the primary summary (§7.3). */
    suspend fun importTodoChecks(byRecording: Map<Long, Set<String>>) = db.withTransaction {
        for ((recId, keys) in byRecording) {
            if (keys.isEmpty()) continue
            val p = dao.primary(recId) ?: continue
            if (p.todoStateJson == null) dao.update(p.copy(todoStateJson = json.encodeToString(setSer, keys)))
        }
    }
}
