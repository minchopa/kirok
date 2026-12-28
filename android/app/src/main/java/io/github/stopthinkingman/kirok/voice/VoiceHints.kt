package io.github.stopthinkingman.kirok.voice

/**
 * The one hint about speakers in the header of a recording, most useful first: which side of a call is me, one tap for the
 * other side, names for the speakers without one.
 */
sealed interface VoiceHint {
    data class WhoIsMe(val sides: List<Side>, val counterpart: String?) : VoiceHint
    data class OneTap(val chip: VoiceLearnRules.Chip) : VoiceHint
    data class NameThem(val text: String) : VoiceHint

    /** [clip]: a piece to listen to; null when this side never speaks alone long enough. [name]: given by the user already. */
    data class Side(val speaker: String, val label: String, val clip: VoiceLearnRules.Span?, val name: String)

    /** Closed with X, once per recording. The one-tap chip has no X, as before. */
    val closable: Boolean get() = this !is OneTap
}

object VoiceHints {
    /** "미리듣기 3초". */
    const val CLIP_MS = 3_000L

    data class Input(
        val enabled: Boolean,
        val isCall: Boolean,
        val counterpart: String?,
        val speakers: List<VoiceLearnRules.SpeakerState>,
        /** Speakers whose name is only the AI's guess. */
        val guessed: Set<String>,
        val labels: Map<String, String>,
        val utterances: List<VoiceLearnRules.Utterance>,
        val hasSelfProfile: Boolean,
        val hasAudio: Boolean,
        val closed: Boolean,
    )

    fun of(i: Input, oneTap: VoiceLearnRules.Chip?): VoiceHint? =
        whoIsMe(i)?.takeUnless { i.closed } ?: oneTap?.let(VoiceHint::OneTap) ?: nameThem(i)?.takeUnless { i.closed }

    /** A call of two while my voice is not registered and neither side is known to be me. */
    private fun whoIsMe(i: Input): VoiceHint.WhoIsMe? {
        if (!i.enabled || !i.isCall || i.hasSelfProfile || !i.hasAudio || i.speakers.size != 2) return null
        fun said(s: VoiceLearnRules.SpeakerState) = if (s.speaker in i.guessed || VoiceLearnRules.isDefaultLabel(s.alias)) "" else s.alias.trim()
        if (i.speakers.any { said(it) == VoiceLearner.SELF_NAME }) return null
        return VoiceHint.WhoIsMe(
            i.speakers.map { VoiceHint.Side(it.speaker, i.labels[it.speaker] ?: it.speaker, clip(i.utterances, it.speaker), said(it)) },
            i.counterpart?.takeIf(VoiceLearnRules::isPersonName)?.let(VoiceStore::cleanName),
        )
    }

    private fun nameThem(i: Input): VoiceHint.NameThem? {
        val nameless = i.speakers.filter { it.alias.isBlank() || VoiceLearnRules.isDefaultLabel(it.alias) }
        // A guess looks like a name, but its voice is not stored until the user saves it.
        val open = nameless + i.speakers.filter { it.speaker in i.guessed && it !in nameless }
        if (open.isEmpty()) return null
        // "다음부터 자동 표시" only when naming one of them can really teach the voice.
        val learns = i.enabled && open.any { VoiceLearnRules.learnable(it.decision, i.hasAudio, VoiceLearnRules.spansFor(i.utterances, it.speaker).totalMs) }
        if (nameless.isEmpty() && !learns) return null
        return VoiceHint.NameThem("화자 ${i.speakers.size}명 · " + when {
            !learns -> "이름을 붙일 수 있어요"
            nameless.isEmpty() -> "이름을 확인하면 목소리를 기억해요"
            else -> "이름을 붙이면 다음부터 자동 표시"
        })
    }

    /** The middle [CLIP_MS] of the longest stretch in which [speaker] speaks alone. */
    fun clip(utterances: List<VoiceLearnRules.Utterance>, speaker: String): VoiceLearnRules.Span? {
        val s = VoiceLearnRules.spansFor(utterances, speaker).spans.maxByOrNull { it.durationMs } ?: return null
        val len = minOf(s.durationMs, CLIP_MS)
        val start = (s.startMs + s.endMs - len) / 2
        return VoiceLearnRules.Span(start, start + len)
    }

    /** Both sides are still speakers of the recording. */
    fun stands(hint: VoiceHint.WhoIsMe, speakers: Collection<String>): Boolean = hint.sides.all { it.speaker in speakers }

    /** The side picked before the screen was made anew, unless the sides are others now. */
    fun picked(hint: VoiceHint.WhoIsMe, me: String?): String? = me?.takeIf { id -> hint.sides.any { it.speaker == id } }

    /** The name offered for the other side: what the user called it, else the contact. Empty: asked, and may stay empty. */
    fun otherName(hint: VoiceHint.WhoIsMe, me: String): String =
        hint.sides.firstOrNull { it.speaker != me }?.name?.ifBlank { null } ?: hint.counterpart.orEmpty()

    // ---- list of registered voices

    data class Samples(val counts: String, val channels: String, val hint: String?)

    fun samples(confirmed: Int, auto: Int, mic: Int, call: Int): Samples = Samples(
        "샘플 ${confirmed + auto}개 · 확인 $confirmed · 자동 $auto",
        "마이크 $mic · 통화 $call",
        when {
            mic > 0 && call == 0 -> "통화에서도 알아보려면 통화 녹음에서 한 번 확인해 주세요"
            call > 0 && mic == 0 -> "통화가 아닌 녹음에서도 알아보려면 그 녹음에서 한 번 확인해 주세요"
            else -> null
        },
    )
}
