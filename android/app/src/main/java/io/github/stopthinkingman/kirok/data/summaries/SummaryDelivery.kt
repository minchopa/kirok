package io.github.stopthinkingman.kirok.data.summaries

import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.SummaryMeta
import io.github.stopthinkingman.kirok.network.bridge.SummaryRequest
import io.github.stopthinkingman.kirok.util.Hashing
import io.github.stopthinkingman.kirok.worker.summaryMeta
import io.github.stopthinkingman.kirok.worker.withEvents
import kotlinx.serialization.json.Json

/** Explicit "PC에 다시 저장" / bulk save: re-delivers stored summary results to the bridge's automatic-save sinks. */
object SummaryDelivery {
    private val json = Json { ignoreUnknownKeys = true }

    /** [deliverOne] sent nothing: the user keeps this recording off the PC, also when it is asked for by hand or in bulk. */
    const val EXCLUDED = -1

    /** The number of summaries sent, or [EXCLUDED]. */
    suspend fun deliverOne(g: AppGraph, recordingId: Long): Int {
        val s = g.settings.current()
        if (!s.bridgeConfigured) throw BridgeException.NotConfigured()
        val rec = g.recordings.get(recordingId) ?: return 0
        if (rec.deletedAtMs != null) return 0
        if (recordingId.toString() in s.noSinkIds) return EXCLUDED
        val rows = g.summaries.list(recordingId).filter { it.resultJson != null }
        if (rows.isEmpty()) return 0
        val parsed = rec.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
        // The same text a summary sends (corrections, times, speakers), so the PC's file does not lose them.
        val effective = parsed?.let { EffectiveTranscript.build(it, g.db.transcriptEdits().list(recordingId)) }.orEmpty()
        val names = EffectiveTranscript.names(effective, g.recordings.aliases(recordingId))
        val speakers = EffectiveTranscript.speakers(effective).map { SpeakerLabels.display(it, names) }
        val transcript = if (effective.isEmpty()) rec.transcriptText.orEmpty() else EffectiveTranscript.format(effective, names)
        val meta = rec.summaryMeta(speakers).copy(
            counterparty = rec.counterpart?.trim()?.takeIf { it.isNotBlank() && !it.matches(Regex("[+0-9 ()-]+")) },
        )
        val audioSha = rec.audioSha256?.takeIf { it.isNotBlank() } ?: Hashing.sha256Hex(rec.transcriptText.orEmpty())
        val client = g.bridge(s)
        val templates = g.db.summaryTemplates().active().associateBy { it.id }
        val asked = SummaryPlanner.resolve(rec, rec.sourceId?.let { g.db.watchSources().get(it) }, s) { templates[it] }.wire
        var delivered = 0
        for (row in rows) {
            val result = g.summaries.result(row) ?: continue
            val wire: String
            val custom = if (row.templateKey.startsWith("custom:")) {
                wire = "custom"
                val id = row.templateKey.removePrefix("custom:").toLongOrNull()
                val tmpl = id?.let { g.db.summaryTemplates().get(it) }
                if (tmpl != null) SummaryPlanner.customWire(tmpl)
                else io.github.stopthinkingman.kirok.network.bridge.CustomTemplateWire(row.templateName.ifBlank { "custom" }, "", emptyList())
            } else {
                wire = SummaryWire.template(row, result.type, asked)
                null
            }
            val base = SummaryRequest(
                idempotencyKey = "",
                provider = row.provider.orEmpty(),
                fallbackOrder = emptyList(),
                template = wire,
                transcript = transcript,
                meta = meta,
                customTemplate = custom,
                recordingId = audioSha,
                noSink = false,
            ).let { if (result.events.isEmpty()) it else it.withEvents(s.bridgeCapabilities, rec.recordedAtMs) }
            val request = base.copy(idempotencyKey = SummaryPlanner.requestKey(audioSha, base))
            client.deliverToSinks(request, SummaryWire.result(result, events = request.includeEvents == true))
            delivered++
        }
        if (delivered > 0 && s.bridgeCapabilities.sinks.isNotEmpty()) g.settings.setPcSaved(recordingId, true)
        return delivered
    }

    fun errorMessage(t: Throwable): String = when (t) {
        is BridgeException.NotConfigured -> "PC 브리지가 연결되지 않았어요"
        is BridgeException.WifiOnlyHold -> io.github.stopthinkingman.kirok.data.budget.WifiWait.ASK_BLOCKED
        is BridgeException.Offline -> "PC가 꺼져 있거나 Tailscale 연결이 끊겼어요"
        is BridgeException.Unauthorized -> "PC 브리지를 다시 연결해 주세요"
        is BridgeException.Unsupported -> "PC 브리지를 업데이트하면 PC에 다시 저장할 수 있어요"
        is BridgeException.Api -> io.github.stopthinkingman.kirok.network.bridge.BridgeErrorCodes.messageKo(t.code, t.detail)
        else -> "PC에 저장하지 못했어요: ${t.message.orEmpty()}"
    }
}
