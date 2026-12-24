package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState

/** What the user is told about a voice; [action] is offered as a button. */
data class VoiceMessage(val text: String, val action: Action? = null) {
    enum class Action(val label: String) { TURN_ON("켜기"), DOWNLOAD("받기") }
}

/** One wording for every place that names a speaker. */
object VoiceMessages {
    private const val NOT_LEARNED = "목소리를 기억하지 못했어요"

    fun remembered(name: String) = VoiceMessage("$name 목소리를 기억했어요")

    /** Why the voice was not remembered; null when there was nothing to remember. */
    fun forPlan(plan: VoiceLearnRules.Plan): VoiceMessage? = when (plan) {
        VoiceLearnRules.Plan.SKIP_BLANK_NAME, VoiceLearnRules.Plan.SKIP_DEFAULT_LABEL -> null
        VoiceLearnRules.Plan.SKIP_DISABLED -> VoiceMessage("음성 지문이 꺼져 있어 $NOT_LEARNED", VoiceMessage.Action.TURN_ON)
        VoiceLearnRules.Plan.SKIP_RESTORING -> VoiceMessage("백업을 복원하는 중이라 $NOT_LEARNED")
        VoiceLearnRules.Plan.SKIP_MODEL_MISSING -> VoiceMessage("음성 모델이 없어 $NOT_LEARNED", VoiceMessage.Action.DOWNLOAD)
        VoiceLearnRules.Plan.SKIP_TOO_SHORT -> VoiceMessage("$NOT_LEARNED · 말소리가 5초 이상 필요해요")
        VoiceLearnRules.Plan.SKIP_UNRELIABLE -> VoiceMessage("$NOT_LEARNED · 여러 사람 목소리가 섞였을 수 있어요")
        VoiceLearnRules.Plan.SKIP_NO_AUDIO -> VoiceMessage("원본 녹음이 없어 $NOT_LEARNED")
        VoiceLearnRules.Plan.SKIP_GONE -> VoiceMessage("화자 구분이 바뀌어 이름을 저장하지 않았어요. 다시 확인해 주세요")
        VoiceLearnRules.Plan.USE_STORED, VoiceLearnRules.Plan.EXTRACT -> VoiceMessage("$NOT_LEARNED · 다시 시도해 주세요")
    }

    fun forOutcome(o: VoiceLearner.Outcome): VoiceMessage? = when {
        o.learned -> remembered(o.name)
        o.waits != null -> forWaiting(o.waits)
        else -> forPlan(o.plan)
    }

    /** The name is saved and its voice is learned later, without another tap. */
    fun forWaiting(w: VoiceLearner.Waits): VoiceMessage = when (w) {
        VoiceLearner.Waits.MODEL -> VoiceMessage("음성 모델을 받으면 목소리를 기억할게요", VoiceMessage.Action.DOWNLOAD)
        VoiceLearner.Waits.DOWNLOAD -> VoiceMessage("음성 모델을 받고 나면 목소리를 기억할게요")
        VoiceLearner.Waits.RESTORE -> VoiceMessage("백업 복원이 끝나면 목소리를 기억할게요")
    }

    /**
     * Voices without a decision on this phone can only come from a backup: turned off they would have been erased. Shown
     * until it is closed or the user decides.
     */
    fun offerRestored(s: AppSettings, profiles: Int): Boolean =
        profiles > 0 && !s.voiceIdEnabled && !s.voiceEverSet && !s.voiceRestoredClosed && !s.restoreInProgress

    /** The line under the names of the speaker sheet. [model]: null while it is not known yet. */
    fun footer(enabled: Boolean, model: ModelState?): VoiceMessage = when {
        !enabled -> VoiceMessage("음성 지문을 켜면 다음 녹음부터 이름을 자동으로 표시합니다", VoiceMessage.Action.TURN_ON)
        model == null || model == ModelState.Ready -> VoiceMessage("이름을 저장하면 그 화자의 목소리를 이 기기에 기억합니다.")
        model is ModelState.Failed || model == ModelState.Absent -> VoiceMessage("음성 모델을 받으면 저장한 이름을 기억합니다", VoiceMessage.Action.DOWNLOAD)
        model == ModelState.WaitingWifi -> VoiceMessage("Wi‑Fi에 연결되면 모델을 받고 저장한 이름을 기억합니다")
        else -> VoiceMessage("모델을 받는 중 · 끝나면 방금 저장한 이름을 기억합니다")
    }

    /** Turned on before the app added voices on its own: what the switch asks first. */
    fun autoOffer(s: AppSettings): String? = "새로 생긴 기능입니다. 켜면 안내를 먼저 보여 드립니다".takeIf { s.voiceIdEnabled && !s.voiceAutoAgreed }

    /** Under the switches of the settings: what is on now, not what could be. */
    fun settingsFooter(enabled: Boolean, autoLearn: Boolean): String = listOfNotNull(
        "등록한 목소리와 일치하면 화자 대신 이름을 표시합니다.",
        when {
            !enabled -> null
            autoLearn -> "확실하게 일치한 목소리는 자동으로 보강됩니다. 통화 녹음은 자동 보강하지 않습니다."
            else -> "자동 보강이 꺼져 있어, 직접 이름을 붙이거나 확인한 목소리만 기억합니다."
        },
        "음성 지문은 이 기기에 저장되며, 백업에 포함하면 등록된 목소리가 백업에도 저장됩니다.",
    ).joinToString(" ")

    /** Several speakers saved at once: the remembered names in one line, then each reason once. */
    fun forOutcomes(all: List<VoiceLearner.Outcome>): List<VoiceMessage> {
        val names = all.filter { it.learned }.map { it.name }.distinct()
        return listOfNotNull(names.takeIf { it.isNotEmpty() }?.let { remembered(it.joinToString(", ")) }) +
            all.filterNot { it.learned }.mapNotNull(::forOutcome).distinct()
    }
}
