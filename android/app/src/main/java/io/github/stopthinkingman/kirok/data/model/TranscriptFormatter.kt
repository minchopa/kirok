package io.github.stopthinkingman.kirok.data.model

object TranscriptFormatter {
    fun timestamp(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    /** Speaker-labelled text ("[00:12] 김팀장: ...") with user aliases applied; plain text if not diarized. */
    fun format(t: Transcript, aliases: Map<String, String> = emptyMap()): String {
        if (t.words.isEmpty()) return t.text
        val names = SpeakerLabels.names(t.speakers, aliases)
        return t.utterances().joinToString("\n") { u ->
            val who = if (u.speaker != null) SpeakerLabels.display(u.speaker, names) + ": " else ""
            "[${timestamp(u.startMs)}] $who${u.text}"
        }
    }
}
