package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules

/**
 * What is typed in the speaker sheet and not saved yet, by speaker and never by position: the screen is made anew by a
 * rotation, a theme, a font or a size, and the list of speakers may change below the fingers.
 *
 * Only a field the user touched is held here. The others show the stored name, also one that arrives meanwhile.
 * [key]: the transcript ([io.github.stopthinkingman.kirok.data.diarize.TranscriptKey]) the speakers belong to. Separating
 * again gives every speaker a new id, a new transcript may use the same ids for other people.
 */
data class SpeakerDraft(
    val key: String,
    val typed: Map<String, Typed> = emptyMap(),
    /** Joined with another speaker: saved even when the name is the one it had. */
    val merged: Set<String> = emptySet(),
    /** Confirmed with a button of its own, which saved it. */
    val handled: Set<String> = emptySet(),
    /** The speaker a frequent name goes to; null is the first one. */
    val target: String? = null,
    /** The speaker whose field has the cursor, or had it last. */
    val field: String? = null,
    /** Something typed belonged to a speaker who is gone. */
    val dropped: Boolean = false,
) {
    /** [base]: the stored name when the typing began. */
    data class Typed(val base: String, val text: String)

    fun value(speaker: String, stored: Map<String, String>): String = typed[speaker]?.text ?: stored[speaker].orEmpty()

    fun type(speaker: String, text: String, stored: Map<String, String>): SpeakerDraft {
        val base = typed[speaker]?.base ?: stored[speaker].orEmpty()
        return if (text == base && speaker !in merged) copy(typed = typed - speaker)
        else copy(typed = typed + (speaker to Typed(base, text)), handled = handled - speaker)
    }

    /** Both get the name of [other], or its number when it has none. */
    fun merge(speaker: String, other: String, otherLabel: String, stored: Map<String, String>): SpeakerDraft {
        val name = value(other, stored).ifBlank { otherLabel }
        return copy(merged = merged + speaker + other).type(speaker, name, stored).type(other, name, stored)
    }

    /** The button saves the name by itself: the field shows what is stored again. */
    fun handle(speaker: String): SpeakerDraft = copy(typed = typed - speaker, merged = merged - speaker, handled = handled + speaker)

    /**
     * How the stored name came; null when it is the user's own. While it is being changed the line stays, in other words:
     * a line that goes away at the first letter takes the cursor out of the field below it.
     */
    fun auto(speaker: String, stored: Map<String, String>, ai: Set<String>, learned: Set<String>, found: Set<String>): Auto? = when {
        stored[speaker].isNullOrBlank() || speaker in handled -> null
        value(speaker, stored) != stored[speaker] -> if (speaker in ai || speaker in learned || speaker in found) Auto("직접 입력", asks = false, undo = true) else null
        speaker in ai -> Auto("자동 · AI 추정", asks = true)
        speaker in learned -> Auto("자동 · 목소리로 알아봄", asks = true)
        speaker in found -> Auto("자동 · 목소리로 알아봄", asks = false)
        else -> null
    }

    /** How a name came here without the user. [asks]: "맞아요" would teach the app something it does not know for sure. */
    data class Auto(val by: String, val asks: Boolean, val undo: Boolean = false)

    /** Back to the stored name. */
    fun undo(speaker: String): SpeakerDraft = copy(typed = typed - speaker, merged = merged - speaker)

    /** The cursor stays with this speaker until another one gets it: buttons do not take it, only a changing screen does. */
    fun focus(speaker: String): SpeakerDraft = copy(field = speaker, target = speaker)

    /** The draft for the speakers there are now. Nothing moves to another speaker: what belongs to nobody is left out. */
    fun kept(key: String, speakers: Collection<String>): SpeakerDraft {
        if (key != this.key) return SpeakerDraft(key, dropped = dropped || typed.isNotEmpty())
        val gone = typed.keys.any { it !in speakers }
        return copy(
            typed = typed.filterKeys { it in speakers }, merged = merged.filterTo(mutableSetOf()) { it in speakers },
            handled = handled.filterTo(mutableSetOf()) { it in speakers },
            target = target?.takeIf { it in speakers }, field = field?.takeIf { it in speakers }, dropped = dropped || gone,
        )
    }

    /** Stored names of the [seen] speakers that are left as they are; some are saved again for their voice ([io.github.stopthinkingman.kirok.voice.VoiceStatus.keep]). */
    fun untouched(stored: Map<String, String>, seen: Collection<String> = stored.keys): Map<String, String> =
        stored.filter { (sp, name) -> sp in seen && name.isNotBlank() && value(sp, stored).trim() == name.trim() } - toSave().keys

    fun toSave(): Map<String, String> =
        VoiceLearnRules.namesToSave(typed.mapValues { it.value.base }, typed.mapValues { it.value.text }, merged, handled)

    /** What "내 목소리로 등록" does. */
    enum class SelfTap { WAIT, CONSENT, REGISTER }

    companion object {
        /** [voiceOn] is null until the settings are read: registering then would keep the name only, and say so to nobody. */
        fun selfTap(voiceOn: Boolean?): SelfTap = when (voiceOn) {
            null -> SelfTap.WAIT
            false -> SelfTap.CONSENT
            true -> SelfTap.REGISTER
        }

        const val GUESS_NOTE = "AI가 추정한 이름도 저장하면 그 목소리로 기억합니다. 틀리면 먼저 고쳐 주세요."
        const val AUTO_NOTE = "‘자동’은 앱이 붙인 이름입니다. 틀리면 바로 고칠 수 있어요."

        /** A voice that may be a registered one. */
        fun maybe(name: String, isSelf: Boolean): String = if (isSelf) "내 목소리일 수 있어요" else "${name}일 수 있어요"

        const val DROPPED = "화자 구분이 바뀌어 입력하던 이름을 비웠습니다"

        val Saver: Saver<SpeakerDraft, Any> = listSaver(
            save = {
                listOf(
                    it.key, ArrayList(it.typed.flatMap { (id, t) -> listOf(id, t.base, t.text) }), ArrayList(it.merged), ArrayList(it.handled),
                    it.target.orEmpty(), it.field.orEmpty(), it.dropped,
                )
            },
            restore = {
                fun list(i: Int) = (it[i] as List<*>).map { s -> s as String }
                SpeakerDraft(
                    it[0] as String, list(1).chunked(3).associate { (id, base, text) -> id to Typed(base, text) }, list(2).toSet(), list(3).toSet(),
                    (it[4] as String).ifEmpty { null }, (it[5] as String).ifEmpty { null }, it[6] as Boolean,
                )
            },
        )
    }
}
