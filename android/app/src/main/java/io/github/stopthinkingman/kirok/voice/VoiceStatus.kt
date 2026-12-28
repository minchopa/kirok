package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Plan

/** What the speaker sheet says about the voice of one speaker, and what 저장 does for a name that was not touched. */
object VoiceStatus {
    data class Facts(
        val enabled: Boolean,
        val modelReady: Boolean,
        /** What naming this speaker would do, apart from the switch and the model. */
        val plan: Plan,
        /** The stored name, blank without one. */
        val name: String = "",
        /** [io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity.origin] of the stored name. */
        val origin: String? = null,
        /** The stored name is linked to a registered voice. */
        val linked: Boolean = false,
        val working: Boolean = false,
        /** In the list of names to learn later. */
        val waiting: Boolean = false,
        /** How the last attempt ended, when it failed. */
        val failed: Plan? = null,
    )

    /** [canTry]: "목소리 기억하기" is offered. */
    data class Line(val text: String, val canTry: Boolean = false)

    private const val NOT = "목소리 미등록"

    /** [typed]: what the field shows. [registered]: names of all registered voices. */
    fun line(f: Facts, typed: String, registered: Set<String>): Line {
        val name = typed.trim()
        val changed = name != f.name.trim()
        val nameless = name.isEmpty() || VoiceLearnRules.isDefaultLabel(name)
        fun not(why: String, canTry: Boolean = false) = Line("$NOT · $why", canTry)
        return when {
            f.working -> Line("목소리를 기억하는 중")
            f.linked && !changed -> Line("목소리 등록됨")
            !f.enabled -> not("음성 지문이 꺼져 있어요")
            f.plan == Plan.SKIP_NO_AUDIO -> not("원본 녹음이 없어요")
            f.plan == Plan.SKIP_TOO_SHORT -> not("말소리가 5초보다 짧아요")
            nameless -> not("이름을 붙이면 기억해요")
            !f.modelReady && f.waiting && !changed -> not("음성 모델을 받으면 기억해요")
            changed -> not("저장하면 기억해요", canTry = true)
            f.failed == Plan.SKIP_UNRELIABLE -> not("여러 사람 목소리가 섞였을 수 있어요", canTry = true)
            f.failed != null -> not("기억하지 못했어요. 다시 시도해 주세요", canTry = true)
            !f.modelReady -> not("음성 모델이 없어요", canTry = true)
            name in registered -> Line("등록된 사람 · 이 녹음의 목소리는 미등록", canTry = true)
            f.origin == "ai" -> not("AI가 추정한 이름이에요", canTry = true)
            else -> Line(NOT, canTry = true)
        }
    }

    /** The same in a word, for the header of the recording. [known]: the app has a voice for this name. */
    enum class Brief(val label: String, val known: Boolean = false) {
        WORKING("기억하는 중"), DONE("등록됨", true), PERSON("등록된 사람", true), FAILED("등록 실패"), NOT("미등록")
    }

    /** Read from [line], so that the header never says something else than the sheet. */
    fun brief(f: Facts, registered: Set<String>): Brief {
        val text = line(f, f.name, registered).text
        return when {
            f.working -> Brief.WORKING
            f.linked -> Brief.DONE
            !text.startsWith(NOT) -> Brief.PERSON
            f.failed != null && text != line(f.copy(failed = null), f.name, registered).text -> Brief.FAILED
            else -> Brief.NOT
        }
    }

    /**
     * Names that 저장 saves again although nobody changed them: the AI's guesses, which the user has now seen and kept, and
     * the user's own names whose voice was never stored. A voice the user deleted keeps its name with the origin 'voice':
     * only the button brings that one back.
     */
    fun again(all: Map<String, Facts>, registered: Set<String>): Map<String, String> =
        all.filterValues { (it.origin == "ai" || it.origin == "user") && line(it, it.name, registered).canTry }.mapValues { it.value.name.trim() }

    /**
     * [again] as it is when the names are saved, not when the sheet was drawn. [shown]: the names the user saw and left. One
     * that is called something else by now was changed after that, and one that is being learned needs nothing.
     */
    fun keep(now: Map<String, Facts>, registered: Set<String>, shown: Map<String, String>): Map<String, String> =
        again(now, registered).filter { (speaker, name) -> shown[speaker]?.trim() == name }
}
