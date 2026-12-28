package io.github.stopthinkingman.kirok.network.bridge

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/*
 * Bridge contract (matches bridge/internal/server; decoded leniently):
 *   GET  /v1/health          → {"ok":true,"providers":{"claude":{"name","installed","enabled","version","error"}},"fallback_order":[..]}
 *                               (a list form [{"name":..}] is accepted too)
 *   POST /v1/summaries       ← {"idempotency_key","provider"(""=auto),"fallback_order":[..],"template","transcript",
 *                               "meta":{"title_hint","folder_type","duration_sec","recorded_at","speakers":[..]}}
 *                            → 202 {"job_id","status"} (or 200 full job view on an idempotent hit)
 *   GET  /v1/summaries/{id}  → {"job_id","status":"queued|running|done|failed","provider_used","error_code","error_message","result"}
 *   Errors (non-2xx)         → {"error_code","error_message"}; 401 = bad/missing bearer token
 *   Result JSON              → {"title","type","summary","keywords","call_details"|"meeting_details"|"lecture_details"|"memo_details"}
 *   QR pairing payload       → {"v":1,"type":"kirok-bridge","url":"https://..","token":".."}
 *
 * v0.2 additions (fields are only ever added; old bridges ignore unknown request fields, see V2_UX_PLAN §6):
 *   GET  /v1/health          → + "version", "capabilities":{"ask":bool,"mindmap":bool,"templates":[..]}
 *                               (absent → ask=false, mindmap=false, templates = the 5 legacy ones)
 *   POST /v1/summaries       ← + "include_mindmap":true (only sent when the bridge advertises mindmap)
 *   Result JSON              → + "mindmap":{"label","t","children":[{..}|"leaf"]}, "interview_details", "brief_details"
 *   POST /v1/ask             ← {"question","transcript","summary","history":[{"role","text"}],"meta":{..},"provider","fallback_order"}
 *                            → 200 {"answer","citations":[{"t","quote"}],"follow_ups":[..],"provider_used","elapsed_ms"}
 *                              404/405 (old bridge) → BridgeException.Unsupported; 429 busy; 504 timeout
 *
 * v0.3 additions (V3_PLAUD_PLAN.md §8; all optional, sent only when advertised):
 *   GET  /v1/health          → capabilities + custom_template, notes, glossary, evidence, summary_language, ask_multi, polish
 *   POST /v1/summaries       ← + "custom_template":{name,instructions,sections}, "language", "notes":[{t,kind,text}],
 *                               "glossary":[{term,misheard,note}], "include_evidence"
 *   Result JSON              → + "custom_details":{sections:[{heading,items}],action_items}, "evidence":[{section,index,sub,u}]
 *   POST /v1/polish, GET /v1/polish/{id} (Phase 2 UI)
 *   POST /v1/correct, GET /v1/correct/{id} (bridge 0.7.0, capabilities.correct)
 *
 * bridge 0.8.0 (capabilities.events):
 *   POST /v1/summaries, /v1/sinks/deliver ← + "include_events":true, "recorded_at" with the phone's UTC offset
 *   Result JSON              → + "events":[{title,date,start,end,end_date,when,note}] (all strings, "" = not known)
 */

data class ProviderStatus(
    val name: String,
    val installed: Boolean = false,
    val enabled: Boolean = true,
    val loggedIn: Boolean? = null,
    val version: String? = null,
    val message: String? = null,
    val lastOkAt: String? = null,
    val lastError: String? = null,
)

data class BridgeHealth(
    val ok: Boolean,
    val version: String?,
    val providers: List<ProviderStatus>,
    val fallbackOrder: List<String> = emptyList(),
    val capabilities: BridgeCapabilities = BridgeCapabilities.LEGACY,
)

/** What the connected bridge can do; cached in DataStore so the UI doesn't flicker offline. */
@Serializable
data class BridgeCapabilities(
    val ask: Boolean = false,
    val mindmap: Boolean = false,
    val templates: List<String> = LEGACY_TEMPLATES,
    // ---- v0.3
    val customTemplate: Boolean = false,
    val notes: Boolean = false,
    val glossary: Boolean = false,
    val evidence: Boolean = false,
    val summaryLanguage: Boolean = false,
    val askMulti: Boolean = false,
    val polish: Boolean = false,
    /** bridge 0.7.0 `POST /v1/correct` (AI 보정, 추측). */
    val correct: Boolean = false,
    @SerialName("speaker_labels") val speakerLabels: Boolean = false,
    @SerialName("auto_interview") val autoInterview: Boolean = false,
    val transcribe: Boolean = false,
    val updates: Boolean = false,
    val transcribeEngine: String? = null,
    // ---- bridge v0.5.0 backup (BACKUP_PLAN §4.3)
    val backup: Boolean = false,
    val backupAudio: Boolean = false,
    val backupFormat: Int = 0,
    /** `limits.backup_object_mb` / `limits.backup_audio_mb` (0 = not advertised). */
    val backupObjectMb: Int = 0,
    val backupAudioMb: Int = 0,
    // ---- bridge v0.6.0 automatic save sinks
    val sinks: List<String> = emptyList(),
    /** bridge 0.7.2 `PUT /v1/providers/order`. */
    @SerialName("provider_order") val providerOrder: Boolean = false,
    /** bridge 0.7.4 `/v1/automation/level`: a tool on the PC whose level can be changed. */
    @SerialName("automation_level") val automationLevel: Boolean = false,
    /** bridge 0.8.0: `events` in the summary. */
    val events: Boolean = false,
    /** bridge 0.9.0: the web library, and the readable files next to the PC backup. */
    val library: Boolean = false,
    val readable: Boolean = false,
) {
    fun supportsTemplate(wire: String): Boolean = wire in templates

    companion object {
        val LEGACY_TEMPLATES = listOf("auto", "call", "meeting", "lecture", "memo")
        val LEGACY = BridgeCapabilities()
    }
}

@Serializable
data class SummaryMeta(
    @SerialName("title_hint") val titleHint: String? = null,
    @SerialName("folder_type") val folderType: String? = null,
    @SerialName("duration_sec") val durationSec: Double? = null,
    @SerialName("recorded_at") val recordedAt: String? = null,
    val speakers: List<String> = emptyList(),
    val counterparty: String? = null,
)

@Serializable
data class SummaryRequest(
    @SerialName("idempotency_key") val idempotencyKey: String,
    /** Preferred provider; empty = use [fallbackOrder] only. */
    val provider: String,
    @SerialName("fallback_order") val fallbackOrder: List<String>,
    val template: String,
    val transcript: String,
    val meta: SummaryMeta,
    /** Only set (true) when the bridge advertises `capabilities.mindmap`; null is omitted from the JSON. */
    @SerialName("include_mindmap") val includeMindmap: Boolean? = null,
    // ---- v0.3: null/empty is omitted (explicitNulls=false, encodeDefaults=false) so old bridges see the v0.2 body.
    @SerialName("custom_template") val customTemplate: CustomTemplateWire? = null,
    val language: String? = null,
    val notes: List<NoteWire>? = null,
    val glossary: List<GlossaryWire>? = null,
    @SerialName("include_evidence") val includeEvidence: Boolean? = null,
    @SerialName("speaker_ids") val speakerIds: List<String>? = null,
    @SerialName("auto_include_interview") val autoIncludeInterview: Boolean? = null,
    // ---- v0.5.0/bridge 0.6.0 sinks (M4)
    @SerialName("recording_id") val recordingId: String? = null,
    @SerialName("no_sink") val noSink: Boolean = false,
    /** Only set (true) when the bridge advertises `capabilities.events`; then `meta.recorded_at` carries the phone's offset. */
    @SerialName("include_events") val includeEvents: Boolean? = null,
)

@Serializable
data class CustomTemplateWire(val name: String, val instructions: String, val sections: List<String> = emptyList())

/** [kind]: `note` | `photo` | `mark`; [t]: `mm:ss` / `h:mm:ss` or "" (whole recording). */
@Serializable
data class NoteWire(val t: String, val kind: String, val text: String)

@Serializable
data class GlossaryWire(val term: String, val misheard: List<String>? = null, val note: String? = null)

/** `POST /v1/polish` (§8.4): at most 60 utterances / 12000 chars per request (the app sends 40 / 6000). */
@Serializable
data class PolishRequest(
    @SerialName("idempotency_key") val idempotencyKey: String,
    val utterances: List<PolishUtteranceWire>,
    val glossary: List<GlossaryWire>? = null,
    val provider: String = "",
    @SerialName("fallback_order") val fallbackOrder: List<String> = emptyList(),
)

@Serializable
data class PolishUtteranceWire(val u: Int, val text: String)

/** `POST /v1/correct` (bridge 0.7.0): same limits as polish; the app sends 40 utterances / 6000 chars. */
@Serializable
data class CorrectRequest(
    @SerialName("idempotency_key") val idempotencyKey: String,
    val utterances: List<PolishUtteranceWire>,
    val glossary: List<GlossaryWire>? = null,
    val provider: String = "",
    @SerialName("fallback_order") val fallbackOrder: List<String> = emptyList(),
)

/** One validated AI correction candidate (`result.corrections[]`). Never applied without the user's accept. */
@Serializable
data class CorrectionWire(
    val u: Int,
    val from: String,
    val to: String,
    val kind: String,
    val confidence: String,
    val reason: String = "",
)

@Serializable
data class AskTurn(val role: String, val text: String)

@Serializable
data class AskMeta(
    @SerialName("title_hint") val titleHint: String? = null,
    @SerialName("duration_sec") val durationSec: Double? = null,
    @SerialName("recorded_at") val recordedAt: String? = null,
    val speakers: List<String> = emptyList(),
)

@Serializable
data class AskRequest(
    val question: String,
    val transcript: String,
    val summary: String? = null,
    val history: List<AskTurn> = emptyList(),
    val meta: AskMeta = AskMeta(),
    val provider: String = "",
    @SerialName("fallback_order") val fallbackOrder: List<String> = emptyList(),
    // ---- v0.3 (§8.3): null is omitted (explicitNulls=false) so a single-recording Ask keeps the v0.2 body.
    val sources: List<AskSourceWire>? = null,
    val glossary: List<GlossaryWire>? = null,
) {
    companion object {
        const val MAX_QUESTION = 1000
        const val MAX_HISTORY_PAIRS = 3
        const val MAX_HISTORY_TEXT = 2000
    }
}

/** One recording of a multi-recording question: [ref] is a per-request `r<n>`, never a DB id (§6.7). */
@Serializable
data class AskSourceWire(
    val ref: String,
    val title: String,
    @SerialName("recorded_at") val recordedAt: String = "",
    val summary: String = "",
    val excerpt: String = "",
)

/** [ref]/[u] are only set in multi-recording answers. */
@Serializable
data class AskCitation(val t: String = "", val quote: String = "", val ref: String? = null, val u: Int? = null)

@Serializable
data class AskResponse(
    val answer: String,
    val citations: List<AskCitation> = emptyList(),
    @SerialName("follow_ups") val followUps: List<String> = emptyList(),
    @SerialName("provider_used") val providerUsed: String? = null,
    @SerialName("elapsed_ms") val elapsedMs: Long? = null,
)

data class BridgeError(val code: String = "unknown", val message: String? = null)

data class SummaryJob(
    val id: String,
    val status: String,
    val provider: String? = null,
    val result: JsonElement? = null,
    val error: BridgeError? = null,
) {
    val isDone: Boolean get() = status.lowercase() in setOf("done", "completed", "succeeded", "success")
    val isFailed: Boolean get() = status.lowercase() in setOf("failed", "error", "cancelled", "canceled")
}

data class BridgePairing(val url: String, val token: String)
