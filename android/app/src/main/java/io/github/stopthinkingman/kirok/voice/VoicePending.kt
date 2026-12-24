package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.util.Hashing
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * A speaker the user named before the voice model was there. The name is not in here: it is read when the voice is
 * learned. [transcript]: the speakers this was said about ([VoicePending.key]). [tries]: attempts that never came back.
 */
@Serializable
data class PendingVoice(val recordingId: Long, val speaker: String, val transcript: String, val isSelf: Boolean = false, val tries: Int = 0)

/** The rules of the names that wait for the voice model (kept in the settings, emptied when fingerprints are turned off). */
object VoicePending {
    const val MAX = 50
    /** An attempt that ends with the process is counted; after this many the entry goes, so that it cannot stop every start. */
    const val MAX_TRIES = 3

    private val json = Json { ignoreUnknownKeys = true }
    private val list = ListSerializer(PendingVoice.serializer())

    fun parse(raw: String?): List<PendingVoice> =
        if (raw.isNullOrBlank()) emptyList() else runCatching { json.decodeFromString(list, raw) }.getOrDefault(emptyList())

    fun encode(all: List<PendingVoice>): String = json.encodeToString(list, all)

    /** The newest [MAX]; one entry per speaker of a recording. */
    fun add(all: List<PendingVoice>, p: PendingVoice): List<PendingVoice> =
        (all.filterNot { it.recordingId == p.recordingId && it.speaker == p.speaker } + p).takeLast(MAX)

    /** Which words belong to which speaker. Another transcription or separation gives another key, even with the same words. */
    fun key(t: Transcript): String = Hashing.sha256Hex(t.words.joinToString(",") { "${it.startMs}-${it.endMs}-${it.speaker}" }).take(32)

    /** What is known about the recording of an entry now. */
    data class Now(
        val exists: Boolean,
        /** In the trash: its deletion can still be undone. */
        val deleted: Boolean = false,
        val key: String? = null,
        val alias: SpeakerAliasEntity? = null,
        /** Name of the profile the alias is linked to. */
        val profileName: String? = null,
    )

    sealed interface Next {
        data class Learn(val name: String, val isSelf: Boolean) : Next
        data object Keep : Next
        data object Drop : Next
    }

    fun next(p: PendingVoice, now: Now): Next {
        val alias = now.alias
        val name = alias?.alias?.trim().orEmpty()
        return when {
            !now.exists || p.tries >= MAX_TRIES -> Next.Drop
            now.deleted -> Next.Keep
            now.key != p.transcript -> Next.Drop
            name.isEmpty() || VoiceLearnRules.isDefaultLabel(name) -> Next.Drop
            // Learned already (the process ended before the entry was removed, or the user saved the name again).
            alias?.profileId != null && now.profileName == name -> Next.Drop
            alias?.origin != "user" -> Next.Drop
            else -> Next.Learn(name, p.isSelf && name == VoiceLearner.SELF_NAME)
        }
    }

    interface Env {
        /** On, no restore running and the model is there. */
        suspend fun usable(): Boolean
        suspend fun all(): List<PendingVoice>
        suspend fun change(p: PendingVoice, to: PendingVoice?)
        suspend fun now(p: PendingVoice): Now
        suspend fun learn(p: PendingVoice, name: String, isSelf: Boolean): VoiceLearner.Outcome
    }

    /** Learns the first entry that can be learned; what it passes by goes into [kept]. Null: nothing (more) can be learned now. */
    suspend fun learnNext(env: Env, kept: MutableSet<PendingVoice>): VoiceLearner.Outcome? {
        for (p in env.all()) {
            if (p in kept) continue
            if (!env.usable()) return null
            when (val next = next(p, env.now(p))) {
                Next.Drop -> env.change(p, null)
                Next.Keep -> kept += p
                is Next.Learn -> {
                    val trying = p.copy(tries = p.tries + 1)
                    env.change(p, trying)
                    val o = env.learn(p, next.name, next.isSelf)
                    // The model or the permission to write went away in between: not a failed attempt.
                    val blocked = o.plan == VoiceLearnRules.Plan.SKIP_MODEL_MISSING || o.plan == VoiceLearnRules.Plan.SKIP_RESTORING
                    env.change(trying, if (blocked) p else null)
                    return if (blocked) null else o
                }
            }
        }
        return null
    }
}
