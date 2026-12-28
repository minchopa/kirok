package io.github.stopthinkingman.kirok.ui.home

/**
 * Home "시작 체크리스트" (RELEASE_PLAN §2.2): what onboarding let the user skip. Pure rules so they can be unit tested;
 * the card only feeds in what it observed on this device.
 */
enum class ChecklistItem(val wire: String) {
    AUDIO_PERMISSION("audio_permission"),
    BATTERY("battery"),
    CALL_RECORDING("call_recording"),
    BRIDGE("bridge"),
    FIRST_RECORDING("first_recording"),
    SPEAKER_MODEL("speaker_model"),
    VOICE_NAMES("voice_names"),
}

/** What the device currently says, independent of any manual acknowledgement. */
data class ChecklistFacts(
    val audioGranted: Boolean,
    val batteryUnrestricted: Boolean,
    val bridgeConfigured: Boolean,
    val hasTranscribedRecording: Boolean,
    /** The two models that separate speakers on this phone; null: this build has none, so there is no row. */
    val speakerModel: Boolean?,
    val voiceNames: Boolean,
)

data class ChecklistRow(val item: ChecklistItem, val done: Boolean)

object ChecklistRules {
    /** Items that allow explicit acknowledgement. */
    val MANUAL = setOf(ChecklistItem.BRIDGE, ChecklistItem.CALL_RECORDING, ChecklistItem.BATTERY, ChecklistItem.FIRST_RECORDING, ChecklistItem.SPEAKER_MODEL, ChecklistItem.VOICE_NAMES)

    fun rows(facts: ChecklistFacts, acked: Set<String>): List<ChecklistRow> = ChecklistItem.entries.filter { it != ChecklistItem.SPEAKER_MODEL || facts.speakerModel != null }.map { item ->
        val auto = when (item) {
            ChecklistItem.AUDIO_PERMISSION -> facts.audioGranted
            ChecklistItem.BATTERY -> facts.batteryUnrestricted
            ChecklistItem.CALL_RECORDING -> false
            ChecklistItem.BRIDGE -> facts.bridgeConfigured
            ChecklistItem.FIRST_RECORDING -> facts.hasTranscribedRecording
            ChecklistItem.SPEAKER_MODEL -> facts.speakerModel == true
            ChecklistItem.VOICE_NAMES -> facts.voiceNames
        }
        ChecklistRow(item, auto || (item in MANUAL && item.wire in acked))
    }

    fun visible(rows: List<ChecklistRow>, hidden: Boolean): Boolean = !hidden && rows.any { !it.done }

    /** The line on the home: as long as the limits are on, unless the checklist asks for the same thing there. */
    fun batteryLine(rows: List<ChecklistRow>, hidden: Boolean, unrestricted: Boolean): Boolean =
        !unrestricted && !(visible(rows, hidden) && rows.any { it.item == ChecklistItem.BATTERY && !it.done })

    fun progress(rows: List<ChecklistRow>): Pair<Int, Int> = rows.count { it.done } to rows.size
}
