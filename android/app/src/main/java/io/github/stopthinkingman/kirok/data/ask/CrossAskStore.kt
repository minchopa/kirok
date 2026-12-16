package io.github.stopthinkingman.kirok.data.ask

import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.AskMessageEntity
import io.github.stopthinkingman.kirok.data.db.AskThreadEntity
import io.github.stopthinkingman.kirok.data.db.AskThreadMessageEntity
import io.github.stopthinkingman.kirok.data.db.AskThreadSourceEntity
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import kotlinx.serialization.json.Json

/** Room side of "전체 녹음에 질문" (§6.7): candidates, utterances, and saving an exchange with its sources. */
class CrossAskStore(private val db: AppDatabase, private val clock: () -> Long = System::currentTimeMillis) {
    private val json = Json { ignoreUnknownKeys = true }

    fun observeThreads() = db.askThreads().observeThreads()
    fun observeMessages(threadId: Long) = db.askThreads().observeMessages(threadId)
    suspend fun messages(threadId: Long) = db.askThreads().messages(threadId)

    /** Follow-up history checked right before sending (see [CrossAsk.history]). */
    suspend fun history(threadId: Long, maxPairs: Int, maxText: Int): CrossAsk.History {
        val msgs = messages(threadId)
        val sources = msgs.associate { it.id to db.askThreads().sourcesOf(it.id).map { s -> s.recordingId } }
        val ids = sources.values.flatten().toSet()
        val ok = ids.associateWith { id -> db.recordings().get(id)?.let(CrossAsk::eligible) == true }
        return CrossAsk.history(msgs, { sources[it].orEmpty() }, { ok[it] == true }, maxPairs, maxText)
    }
    suspend fun deleteThread(id: Long) = db.askThreads().deleteThread(id)

    suspend fun utterances(recordingId: Long): List<EffectiveUtterance> {
        val rec = db.recordings().get(recordingId) ?: return emptyList()
        val t = rec.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
            ?: return emptyList()
        if (t.words.isEmpty()) return emptyList()
        return EffectiveTranscript.build(t, db.transcriptEdits().list(recordingId))
    }

    /** In-scope documents; utterances are only loaded for FTS hits (the rest only sends title / first line). */
    suspend fun prepare(question: String, scope: CrossScope): Pair<List<CrossDoc>, List<Long>> {
        val now = clock()
        val hits = CrossAsk.ftsAny(question)?.let { q -> runCatching { db.recordings().searchIds(q) }.getOrDefault(emptyList()) }.orEmpty()
        val hitSet = hits.toHashSet()
        val docs = db.recordings().askable().filter { scope.matches(it, now) }.map { r ->
            val load = r.id in hitSet
            val lines = if (load) utterances(r.id) else emptyList()
            CrossDoc(
                rec = r,
                utterances = lines,
                aliases = if (load) io.github.stopthinkingman.kirok.data.model.SpeakerLabels.names(
                    lines.mapNotNull { it.originalSpeaker } + EffectiveTranscript.speakers(lines),
                    db.speakerAliases().list(r.id).associate { it.speaker to it.alias },
                ) else emptyMap(),
                summary = r.summaryText,
            )
        }
        return docs to hits
    }

    suspend fun alive(recordingId: Long): Boolean = db.recordings().get(recordingId)?.let(CrossAsk::eligible) == true

    /**
     * Saves question → answer (in that order, one transaction) and records every recording whose excerpt or summary
     * was sent under the answer id, so deleting any of them deletes the pair (§6.7). Returns the thread id, or null
     * when a sent recording was deleted/excluded meanwhile (the exchange is not kept).
     */
    suspend fun save(
        threadId: Long?, scope: CrossScope, scopeJson: String, question: String, answer: String, answerJson: String,
        provider: String?, plan: CrossPlan, cited: Set<Long>, inherited: Set<Long> = emptySet(),
    ): Long? = db.withTransaction {
        val all = (plan.recordedIds + inherited).distinct()
        val alive = all.associateWith { id -> db.recordings().get(id)?.let(CrossAsk::eligible) == true }
        if (!all.all { alive[it] == true }) return@withTransaction null
        val now = clock()
        val dao = db.askThreads()
        val tid = threadId?.takeIf { dao.thread(it) != null }
            ?: dao.insertThread(AskThreadEntity(title = question.take(40), scopeJson = scopeJson, createdAtMs = now, updatedAtMs = now))
        dao.insertMessage(AskThreadMessageEntity(threadId = tid, role = AskMessageEntity.ROLE_USER, text = question, createdAtMs = now))
        val aid = dao.insertMessage(
            AskThreadMessageEntity(threadId = tid, role = AskMessageEntity.ROLE_ASSISTANT, text = answer, citationsJson = answerJson, provider = provider, createdAtMs = now),
        )
        // Sent excerpts plus the recordings behind the history this answer was conditioned on (inherited).
        dao.insertSources(all.map { AskThreadSourceEntity(aid, it, it in cited) })
        dao.thread(tid)?.let { dao.updateThread(it.copy(updatedAtMs = now)) }
        tid
    }

    fun parse(m: AskThreadMessageEntity): CrossAnswerJson =
        m.citationsJson?.let { runCatching { json.decodeFromString(CrossAnswerJson.serializer(), it) }.getOrNull() } ?: CrossAnswerJson()

    fun encode(a: CrossAnswerJson): String = json.encodeToString(CrossAnswerJson.serializer(), a)
}
