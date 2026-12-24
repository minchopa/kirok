package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.voice.VoiceAutoLearn
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import io.github.stopthinkingman.kirok.voice.VoiceMath
import io.github.stopthinkingman.kirok.voice.VoiceStore
import io.github.stopthinkingman.kirok.voice.VoiceThresholds

/**
 * Which voice profile of this phone a profile of a backup belongs to. Two people may have the same name, and a wrong
 * voice in a profile would be recognized (and added to) from then on, so a name alone never joins them.
 */
internal object VoiceMerge {
    class Voice(val modelId: String, val channel: String, val vector: FloatArray)

    /** [voices]: confirmed ones only. */
    class Profile(val id: Long, val uid: String, val name: String, val voices: List<Voice>)

    /**
     * The same uid; else the same name (also one numbered by an earlier restore) with the same voice. Null: someone else,
     * or nothing to tell by.
     */
    fun match(backup: Profile, local: List<Profile>): Profile? =
        local.firstOrNull { backup.uid.isNotBlank() && it.uid == backup.uid }
            ?: local.filter { sameName(it.name, backup.name) }.mapNotNull { p -> likeness(p, backup)?.let { p to it } }.maxByOrNull { it.second }?.first

    /** Null: not the same voice. Different models cannot be compared. Calls only when it is the very same clip. */
    private fun likeness(a: Profile, b: Profile): Double? = a.voices.flatMap { x ->
        b.voices.filter { y -> x.modelId == y.modelId && x.vector.size == y.vector.size }.mapNotNull { y ->
            val c = VoiceMath.cosine(x.vector, y.vector)
            val mic = x.channel == VoiceThresholds.CHANNEL_MIC && y.channel == VoiceThresholds.CHANNEL_MIC
            c.takeIf { mic && it >= VoiceAutoLearn.MIC_MIN || it >= VoiceLearnRules.SAME_SAMPLE_COSINE }
        }
    }.maxOrNull()

    private val NUMBERED = Regex("(.+) \\((\\d{1,3})\\)")

    private fun sameName(local: String, backup: String): Boolean {
        if (local == backup) return true
        val (base, n) = NUMBERED.matchEntire(local)?.destructured ?: return false
        return base == numbered(backup, n.toInt()).removeSuffix(" ($n)")
    }

    private fun numbered(name: String, n: Int): String = " ($n)".let { name.take(VoiceStore.MAX_NAME - it.length).trimEnd() + it }

    /** "가람 (2)": a second person of that name. */
    fun freeName(name: String, taken: Set<String>): String =
        if (name !in taken) name else generateSequence(2) { it + 1 }.map { numbered(name, it) }.first { it !in taken }
}
