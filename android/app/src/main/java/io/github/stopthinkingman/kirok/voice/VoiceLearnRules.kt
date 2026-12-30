package io.github.stopthinkingman.kirok.voice

/**
 * Pure rules for "zero-friction" voice learning: naming a speaker remembers its voice, a two-person call offers a
 * one-tap chip, and the add-someone screen lists recent unregistered speakers. Free of Android types (JVM tests).
 *
 * Length rule (measured with the default CAM++ model on 14 single-speaker 16 kHz clips, energy-gated so only
 * voiced audio counts): 5 s of voiced speech reached the automatic-match bar (≥ 0.60 and ≥ 0.10 ahead of the
 * runner-up) for 14/14 speakers (same-speaker cosine min 0.745 vs. other-speaker max 0.520); a plain 5 s window
 * that still contained silence reached it for 13/14. So enrollment counts voiced time, not wall-clock time.
 * The noise-floor term of [voiced] was added after a device test where a quiet room's steady noise counted as
 * speech; on the 28 clips it leaves voiced time unchanged for 22 and costs the rest 1–3 s of extra recording. The
 * cosine figures above were measured before that term (not re-measured). Peak-normalised, all 14 long clips reach
 * 5 s voiced within 5.3–13.3 s (inside [MAX_RECORD_MS]); at their original, very low level 3 of them do not,
 * because of [ABS_FLOOR] — a very quiet talker far from the mic may need to speak up.
 */
object VoiceLearnRules {
    /** Voiced speech needed for one enrollment sample (direct recording and on-demand extraction). */
    const val MIN_SPEECH_MS = 5_000L
    /** Direct recording gives up when this much wall-clock time passes without enough voiced speech. */
    const val MAX_RECORD_MS = 15_000L
    /** Utterances shorter than this are not used for on-demand extraction. */
    const val MIN_UTTERANCE_MS = 1_500L
    const val TRIM_MS = 200L
    const val MIN_GAP_MS = 200L
    const val MAX_SPANS = 5
    const val MAX_SPAN_MS = 10_000L
    const val MAX_TOTAL_MS = 40_000L
    /** Two stored samples this close are the same clip (re-normalisation only changes the last bits). */
    const val SAME_SAMPLE_COSINE = 0.9995
    /** Preview clip length on the add-someone screen. */
    const val PREVIEW_MS = 5_000L

    enum class Plan {
        /** The recording already has this speaker's vector from identification: enroll it. */
        USE_STORED,
        /** No stored vector (voice ID ran before, utterances too short for identification, …): extract now. */
        EXTRACT,
        SKIP_BLANK_NAME,
        SKIP_DEFAULT_LABEL,
        SKIP_DISABLED,
        SKIP_RESTORING,
        SKIP_MODEL_MISSING,
        /** Extracted for this name, but the clips do not sound like one person. */
        SKIP_UNRELIABLE,
        SKIP_NO_AUDIO,
        SKIP_TOO_SHORT,
        /** The recording has no such speaker any more (separated again while the name was typed): nothing is saved. */
        SKIP_GONE,
        /** Taken back meanwhile: saved again, or the voice was deleted or renamed. Whoever did that knows. */
        SKIP_REVOKED,
    }

    /**
     * What to do when the user names [speaker]-style label [name]. A stored vector is enough even when the audio
     * file is gone; extraction needs the original audio and [MIN_SPEECH_MS] of usable speech. A stored vector that was
     * unreliable is extracted again from the more lenient [spansFor]: now the user has said who it is.
     */
    fun plan(
        name: String,
        defaultLabel: String,
        enabled: Boolean,
        modelReady: Boolean,
        storedDecision: String?,
        audioAvailable: Boolean,
        usableSpeechMs: Long,
    ): Plan {
        val n = name.trim()
        return when {
            n.isEmpty() -> Plan.SKIP_BLANK_NAME
            n == defaultLabel.trim() || DEFAULT_LABEL.matches(n) -> Plan.SKIP_DEFAULT_LABEL
            !enabled -> Plan.SKIP_DISABLED
            !modelReady -> Plan.SKIP_MODEL_MISSING
            storedDecision != null && storedDecision != VoiceMatcher.DECISION_UNRELIABLE -> Plan.USE_STORED
            !audioAvailable -> Plan.SKIP_NO_AUDIO
            usableSpeechMs < MIN_SPEECH_MS -> Plan.SKIP_TOO_SHORT
            else -> Plan.EXTRACT
        }
    }

    /** What the user heard as [row] is still this speaker's. An id alone may stand for someone else after a new transcription. */
    fun same(row: Unregistered, utterances: List<Utterance>): Boolean =
        utterances.any { it.speaker == row.speaker && it.startMs <= row.previewStartMs && it.endMs >= row.previewEndMs }

    data class Learned(val plan: Plan, val learned: Boolean)

    /** Carries out [plan]. [extract] runs at most once and returns the decision for the new vector, null on a failure. */
    suspend fun carryOut(plan: Plan, extract: suspend () -> String?, register: suspend () -> Boolean): Learned = when (plan) {
        Plan.USE_STORED -> Learned(plan, register())
        Plan.EXTRACT -> when (extract()) {
            null -> Learned(plan, false)
            VoiceMatcher.DECISION_UNRELIABLE -> Learned(Plan.SKIP_UNRELIABLE, false)
            else -> Learned(plan, register())
        }
        else -> Learned(plan, false)
    }

    private val DEFAULT_LABEL = Regex("^화자(?:\\s*[0-9A-Za-z]+)?$")
    fun isDefaultLabel(name: String): Boolean = DEFAULT_LABEL.matches(name.trim())

    data class Utterance(val speaker: String?, val startMs: Long, val endMs: Long)
    data class Span(val startMs: Long, val endMs: Long) { val durationMs get() = endMs - startMs }
    data class Spans(val spans: List<Span>, val totalMs: Long)

    /**
     * Spans of [speaker] for on-demand extraction: utterances ≥ [MIN_UTTERANCE_MS], not overlapping (or within
     * [MIN_GAP_MS] of) another speaker, trimmed [TRIM_MS] at both ends, longest first, ≤ [MAX_SPANS] spans of
     * ≤ [MAX_SPAN_MS] (centered), ≤ [MAX_TOTAL_MS] in total. More lenient than identification's picker (3 s / 6 s)
     * because the user has just told us who this is.
     */
    fun spansFor(utterances: List<Utterance>, speaker: String): Spans {
        val all = utterances.filter { !it.speaker.isNullOrBlank() && it.endMs > it.startMs }
        val own = all.filter { it.speaker == speaker && it.endMs - it.startMs >= MIN_UTTERANCE_MS }
        val candidates = own.mapNotNull { u ->
            val blocked = all.any { o ->
                o.speaker != speaker && o.startMs < u.endMs + MIN_GAP_MS && o.endMs > u.startMs - MIN_GAP_MS
            }
            if (blocked) return@mapNotNull null
            val s = u.startMs + TRIM_MS
            val e = u.endMs - TRIM_MS
            if (e - s < 1_000L) return@mapNotNull null
            val len = minOf(e - s, MAX_SPAN_MS)
            val start = (s + e) / 2 - len / 2
            Span(start, start + len)
        }.sortedWith(compareByDescending<Span> { it.durationMs }.thenBy { it.startMs })
        val picked = mutableListOf<Span>()
        var total = 0L
        for (c in candidates) {
            if (picked.size >= MAX_SPANS || total >= MAX_TOTAL_MS) break
            val len = minOf(c.durationMs, MAX_TOTAL_MS - total)
            if (len < 1_000L) break
            val start = (c.startMs + c.endMs) / 2 - len / 2
            picked += Span(start, start + len)
            total += len
        }
        return Spans(picked.sortedBy { it.startMs }, total)
    }

    /** True when [a] and [b] are the same stored clip (used to avoid duplicates and to un-learn a renamed speaker). */
    fun sameSample(a: FloatArray, b: FloatArray): Boolean =
        a.size == b.size && VoiceMath.cosine(a, b) >= SAME_SAMPLE_COSINE

    /** Contact name rather than a phone number (digits, +, -, (), spaces only). */
    fun isPersonName(raw: String?): Boolean {
        val s = raw?.trim().orEmpty()
        return s.isNotEmpty() && s.any { it.isLetter() } && s.length <= VoiceStore.MAX_NAME
    }

    /** Whether [plan] would learn this speaker (given voice ID is usable and the name is real). */
    fun learnable(storedDecision: String?, audioAvailable: Boolean, usableSpeechMs: Long): Boolean =
        plan("이름", "", enabled = true, modelReady = true, storedDecision, audioAvailable, usableSpeechMs)
            .let { it == Plan.USE_STORED || it == Plan.EXTRACT }

    /**
     * Speaker sheet, 저장: what the user typed, picked or merged. Names left as they are come from [VoiceStatus.again].
     */
    fun namesToSave(initial: Map<String, String>, names: Map<String, String>, merged: Set<String>, handled: Set<String>): Map<String, String> =
        names.filter { (id, value) -> id !in handled && (id in merged || initial[id].orEmpty() != value.trim()) }

    // ---- one-tap chip for two-person calls

    data class SpeakerState(
        val speaker: String,
        /** Saved alias text (blank when none). */
        val alias: String,
        /** Profile linked to the alias, if any. */
        val aliasProfileId: Long?,
        /** Voice identification result for this speaker, if any. */
        val decision: String?,
        val matchedProfileId: Long?,
        /** The alias is only the AI's guess. */
        val guessed: Boolean = false,
    )

    data class Chip(val speaker: String, val name: String)

    /**
     * Me: alias linked to my profile, alias equal to my name, or my profile matched — a candidate is enough because
     * my enrollment is usually from the mic, not a call, and cross-channel matches never become automatic. A name the AI only
     * guessed says nothing.
     */
    fun isSelf(s: SpeakerState, selfProfileIds: Set<Long>, selfNames: Set<String>): Boolean =
        (s.aliasProfileId != null && s.aliasProfileId in selfProfileIds) ||
            (!s.guessed && s.alias.isNotBlank() && s.alias.trim() in selfNames) ||
            (s.matchedProfileId != null && s.matchedProfileId in selfProfileIds &&
                (s.decision == VoiceMatcher.DECISION_AUTO || s.decision == VoiceMatcher.DECISION_CANDIDATE))

    /**
     * "○○ 목소리로 기억하기" on a call recording when: voice ID is usable, the call partner's name is known (not just a
     * number), exactly two speakers, one of them is me (alias linked to my profile, alias equal to my name, or my
     * profile matched — a candidate is enough because my enrollment is usually from the mic, not a call), and the
     * other is not yet named or remembered.
     */
    fun oneTapChip(
        enabled: Boolean,
        modelReady: Boolean,
        isCall: Boolean,
        counterpart: String?,
        speakers: List<SpeakerState>,
        selfProfileIds: Set<Long>,
        selfNames: Set<String>,
        canLearn: (speaker: String) -> Boolean,
    ): Chip? {
        if (!enabled || !modelReady || !isCall || !isPersonName(counterpart)) return null
        if (speakers.size != 2 || selfProfileIds.isEmpty()) return null
        val name = VoiceStore.cleanName(counterpart!!)
        val selves = speakers.filter { isSelf(it, selfProfileIds, selfNames) }
        if (selves.size != 1) return null
        val other = speakers.first { it !== selves[0] }
        if (other.aliasProfileId != null) return null // already remembered
        if (!other.guessed && other.alias.isNotBlank() && other.alias.trim() != name) return null // the user named it something else
        if (other.decision == VoiceMatcher.DECISION_AUTO) return null // already recognised
        if (other.decision == VoiceMatcher.DECISION_UNRELIABLE) return null
        if (!canLearn(other.speaker)) return null // the tap would save the name but could not remember the voice
        if (name in selfNames) return null
        // A profile with that name may already exist: the tap then adds this call as another sample.
        return Chip(other.speaker, name)
    }

    // ---- unregistered speakers on the add-someone screen

    data class RecordingInput(
        val recordingId: Long,
        val title: String,
        val recordedMs: Long,
        val audioAvailable: Boolean,
        val counterpart: String?,
        val utterances: List<Utterance>,
        val speakers: List<SpeakerState>,
        /** Default display label per speaker ("화자 1"). */
        val labels: Map<String, String>,
    )

    data class Unregistered(
        val recordingId: Long,
        val speaker: String,
        val label: String,
        val title: String,
        val recordedMs: Long,
        val speechMs: Long,
        val previewStartMs: Long,
        val previewEndMs: Long,
        /** Suggested name (an AI/typed alias, or the call partner of a two-person call). */
        val suggestion: String?,
    )

    /**
     * Speakers in recent recordings (newest first) that could be enrolled with one tap: audio present, enough
     * usable speech, not linked to a profile, not automatically recognised, not unreliable, not me.
     */
    fun unregistered(
        recordings: List<RecordingInput>,
        selfProfileIds: Set<Long>,
        selfNames: Set<String>,
        limit: Int = 12,
    ): List<Unregistered> {
        val out = mutableListOf<Unregistered>()
        for (r in recordings.sortedByDescending { it.recordedMs }) {
            if (!r.audioAvailable) continue
            val selfSpeakers = r.speakers.filter { isSelf(it, selfProfileIds, selfNames) }.map { it.speaker }.toSet()
            for (s in r.speakers) {
                if (s.speaker in selfSpeakers) continue
                if (s.aliasProfileId != null) continue
                if (s.decision == VoiceMatcher.DECISION_AUTO || s.decision == VoiceMatcher.DECISION_UNRELIABLE) continue
                val spans = spansFor(r.utterances, s.speaker)
                if (spans.totalMs < MIN_SPEECH_MS) continue
                val longest = spans.spans.maxByOrNull { it.durationMs } ?: continue
                val previewLen = minOf(longest.durationMs, PREVIEW_MS)
                val suggestion = s.alias.trim().takeIf { it.isNotEmpty() && it !in selfNames }
                    ?: r.counterpart?.takeIf { isPersonName(it) && r.speakers.size == 2 && selfSpeakers.isNotEmpty() }?.let(VoiceStore::cleanName)
                out += Unregistered(
                    recordingId = r.recordingId,
                    speaker = s.speaker,
                    label = r.labels[s.speaker] ?: s.speaker,
                    title = r.title,
                    recordedMs = r.recordedMs,
                    speechMs = spans.totalMs,
                    previewStartMs = longest.startMs,
                    previewEndMs = longest.startMs + previewLen,
                    suggestion = suggestion,
                )
                if (out.size >= limit) return out
            }
        }
        return out
    }

    // ---- voiced audio for direct recording

    const val FRAME = 480 // 30 ms at 16 kHz
    /** Absolute floor (≈ −50 dBFS RMS) so a silent room never counts as speech. */
    const val ABS_FLOOR = 0.003

    /** A voiced frame must be this many times the noise floor (10th-percentile frame RMS), ≈ +9.5 dB. */
    const val NOISE_RATIO = 3.0
    /** Frames at or below this RMS (≈ −100 dBFS) are digital silence, not room noise. */
    private const val DIGITAL_SILENCE = 1e-5

    /**
     * Voiced 30 ms frames of 16 kHz mono [samples]: RMS above max(10 % of the 95th-percentile frame RMS,
     * [NOISE_RATIO] × the 10th-percentile frame RMS, [ABS_FLOOR]). The noise-floor term keeps a steady fan, hum or
     * an auto-gained quiet room from counting as speech; speech has pauses and syllable dips well below its peaks.
     * Enrollment embeds only these frames and counts only their duration.
     */
    fun voiced(samples: FloatArray, count: Int = samples.size): FloatArray {
        val frames = count / FRAME
        if (frames == 0) return FloatArray(0)
        val rms = DoubleArray(frames) { f ->
            var e = 0.0
            for (t in f * FRAME until (f + 1) * FRAME) e += samples[t].toDouble() * samples[t]
            kotlin.math.sqrt(e / FRAME)
        }
        val sorted = rms.sortedArray()
        // Noise floor over frames that carry any signal: a microphone's warm-up zeros must not pull it to 0.
        val live = sorted.filter { it > DIGITAL_SILENCE }
        val floor = if (live.isEmpty()) 0.0 else live[((live.size - 1) * 0.10).toInt()]
        val threshold = maxOf(sorted[((frames - 1) * 0.95).toInt()] * 0.1, floor * NOISE_RATIO, ABS_FLOOR)
        val keep = (0 until frames).filter { rms[it] > threshold }
        val out = FloatArray(keep.size * FRAME)
        keep.forEachIndexed { i, f -> System.arraycopy(samples, f * FRAME, out, i * FRAME, FRAME) }
        return out
    }

    fun voicedMs(samples: FloatArray, count: Int = samples.size): Long = voiced(samples, count).size * 1000L / 16_000

    /** Names the add-someone screen refuses: blank, a default label, or my own profile's name. */
    fun nameProblem(raw: String, selfNames: Set<String>): String? {
        val n = raw.trim()
        return when {
            n.isEmpty() -> "이름을 입력해 주세요"
            DEFAULT_LABEL.matches(n) -> "다른 이름을 입력해 주세요"
            n in selfNames -> "내 목소리는 ‘내 목소리 등록’에서 바꿔 주세요"
            else -> null
        }
    }
}
