package io.github.stopthinkingman.kirok.data.diarize

import io.github.stopthinkingman.kirok.data.model.SpeakerLabels

/**
 * Numbers for new `speaker_N` labels. A label that was ever used for a recording (words, corrections, names, voices)
 * is never given to someone else: names are stored by label, so the next person would inherit the old one's name.
 */
object SpeakerIds {
    private val SHOWN = Regex("화자 (\\d+)")

    /** The number a label is shown with ("speaker_3", "3" and "spk_2" are all "화자 3"), so numbers on screen differ too. */
    private fun number(label: String): Int = SHOWN.matchEntire(SpeakerLabels.display(label))?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun firstFree(used: Collection<String>): Int = (used.maxOfOrNull(::number) ?: 0) + 1

    fun next(used: Collection<String>): String = "speaker_${firstFree(used)}"
}
