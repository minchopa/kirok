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
}

/** What the device currently says, independent of any manual acknowledgement. */
data class ChecklistFacts(
    val audioGranted: Boolean,
    val batteryUnrestricted: Boolean,
    val bridgeConfigured: Boolean,
    val hasTranscribedRecording: Boolean,
)

data class ChecklistRow(val item: ChecklistItem, val done: Boolean)

object ChecklistRules {
    /** Items that can only be confirmed by the user (no API tells us). */
    val MANUAL = setOf(ChecklistItem.CALL_RECORDING, ChecklistItem.BATTERY, ChecklistItem.FIRST_RECORDING)

    fun rows(facts: ChecklistFacts, acked: Set<String>): List<ChecklistRow> = ChecklistItem.entries.map { item ->
        val auto = when (item) {
            ChecklistItem.AUDIO_PERMISSION -> facts.audioGranted
            ChecklistItem.BATTERY -> facts.batteryUnrestricted
            ChecklistItem.CALL_RECORDING -> false
            ChecklistItem.BRIDGE -> facts.bridgeConfigured
            ChecklistItem.FIRST_RECORDING -> facts.hasTranscribedRecording
        }
        // A permission or a bridge that was removed again is not "done" just because it once was.
        ChecklistRow(item, auto || (item in MANUAL && item.wire in acked))
    }

    fun visible(rows: List<ChecklistRow>, hidden: Boolean): Boolean = !hidden && rows.any { !it.done }

    fun progress(rows: List<ChecklistRow>): Pair<Int, Int> = rows.count { it.done } to rows.size
}
