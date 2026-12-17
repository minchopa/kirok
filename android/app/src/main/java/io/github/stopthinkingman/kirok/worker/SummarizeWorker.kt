package io.github.stopthinkingman.kirok.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.data.budget.NetworkHold
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.model.RecorderFilenameParser
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.SummaryParser
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.GlossaryWire
import io.github.stopthinkingman.kirok.network.bridge.SummaryFailurePolicy
import io.github.stopthinkingman.kirok.network.bridge.SummaryMeta
import io.github.stopthinkingman.kirok.network.bridge.SummaryRequest
import io.github.stopthinkingman.kirok.util.Hashing
import io.github.stopthinkingman.kirok.util.NetworkGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.time.Instant

internal suspend fun verifyTemplates(
    settings: AppSettings, explicit: RecordingType, health: suspend () -> BridgeCapabilities,
): AppSettings? {
    if (!explicit.requiresNewBridge && !(explicit == RecordingType.AUTO && settings.defaultTemplate.requiresNewBridge)) return settings
    val caps = health()
    if (explicit.requiresNewBridge && !caps.supportsTemplate(explicit.wire)) return null
    return settings.copy(bridgeCapabilities = caps)
}

/**
 * Sends transcripts (text only) to the user's PC bridge. If the PC is off or unreachable the work stays pending
 * (no API fallback) and is retried on network change, every 15 minutes, on app open, or manually.
 *
 * v3 (§6.1): every result lands in `summaries`. The recording's own summary keeps the v2 state machine
 * (TRANSCRIBED → SUMMARY_PENDING → SUMMARIZING → DONE) and is projected into the recording; additional summaries
 * (other templates, re-generations of a finished recording) only move `summaries.state`.
 */
class SummarizeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val g = context.graph
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun doWork(): Result {
        val s = g.settings.current()
        if (!s.consentGiven) return Result.success()
        // §6.4 ①: a restore is writing the DB; the restore re-arms the queues when it ends.
        if (s.restoreInProgress) return Result.success()
        val id = inputData.getLong(WorkScheduler.KEY_RECORDING_ID, -1)
        val now = System.currentTimeMillis()
        // A SUMMARIZING row that hasn't moved for a while was orphaned by a process kill / worker stop.
        g.recordings.inStates(RecordingState.SUMMARIZING)
            .filter { now - it.updatedAtMs > STALE_SUMMARIZING_MS }
            .forEach { g.recordings.transition(it.id, RecordingState.SUMMARY_PENDING, "요약 대기 중") }
        g.summaries.resetStale(STALE_SUMMARIZING_MS)
        val targets = if (id > 0) listOfNotNull(g.recordings.get(id))
        else g.recordings.inStates(RecordingState.TRANSCRIBED, RecordingState.SUMMARY_PENDING)
        var retryLater = false
        var offline = false
        var primaryWaiting = false
        // v3.1 §1.5: Wi-Fi only is decided per target with the latest settings and network. A hold writes nothing to the
        // row (W5: the rate-limit marker and its time stay intact) and arms only the UNMETERED kick, never retryLater (W4).
        var wifiWait = false
        var primaryDone = false
        for (rec in targets) {
            if (rec.transcriptText == null) continue
            if (rec.state !in setOf(RecordingState.TRANSCRIBED, RecordingState.SUMMARY_PENDING, RecordingState.RETRYING)) continue
            val current = g.settings.current()
            if (!current.consentGiven) break
            if (!bridgeAllowed(current)) { wifiWait = true; break }
            when (summarizePrimary(rec, current)) {
                Outcome.OK -> primaryDone = true
                Outcome.RETRY -> { retryLater = true; primaryWaiting = true }
                // Switched to mobile data after the per-target check: nothing was sent, wait for Wi-Fi.
                Outcome.WIFI -> { wifiWait = true; break }
                // PC unreachable: don't make every pending item wait out its own connect timeout.
                Outcome.OFFLINE -> { retryLater = true; offline = true; break }
            }
        }
        // §6.9: a new recording's primary summary waiting (rate limit, busy) always goes first: extras wait.
        if (!offline && !primaryWaiting && !wifiWait) {
            // Additional summaries of finished recordings (chips), oldest first.
            for (row in g.summaries.pending()) {
                // Before the rate-limit wait: on cellular a waiting row must not arm the 5-minute retry (W4).
                if (!bridgeAllowed(g.settings.current())) { wifiWait = true; break }
                if (io.github.stopthinkingman.kirok.data.summaries.AutoRules.extraWaiting(row, now)) { retryLater = true; continue }
                val rec = g.recordings.get(row.recordingId) ?: continue
                if (rec.deletedAtMs != null || rec.state != RecordingState.DONE || rec.transcriptText == null) continue
                if (id > 0 && rec.id != id && targets.any { it.id == id }) continue
                val current = g.settings.current()
                if (!current.consentGiven) break
                if (!bridgeAllowed(current)) { wifiWait = true; break }
                when (summarizeExtra(rec, row, current)) {
                    Outcome.OK -> Unit
                    Outcome.RETRY -> retryLater = true
                    Outcome.WIFI -> { wifiWait = true; break }
                    Outcome.OFFLINE -> { retryLater = true; break }
                }
            }
        }
        for (wake in NetworkHold.afterSummaryPass(retryLater, wifiWait)) when (wake) {
            NetworkHold.Wake.SUMMARY_RETRY -> WorkScheduler.scheduleSummaryRetry(applicationContext)
            NetworkHold.Wake.SUMMARY_WIFI -> WorkScheduler.scheduleSummarizeOnUnmetered(applicationContext)
            else -> Unit
        }
        // §6.1 트리거: a finished recording is backed up (debounced 2 min, KEEP).
        if (primaryDone) WorkScheduler.backupIfActive(applicationContext, g.settings.current())
        return Result.success()
    }

    private fun bridgeAllowed(s: AppSettings) = UploadPolicy.bridgeAllowed(NetworkGate.isMetered(applicationContext), s.wifiOnly)

    private enum class Outcome { OK, RETRY, OFFLINE, WIFI }

    private suspend fun customs(): Map<Long, io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity> =
        g.db.summaryTemplates().active().associateBy { it.id }

    /** The recording's own summary: v2 state machine + projection. */
    private suspend fun summarizePrimary(rec: RecordingEntity, s: AppSettings): Outcome {
        if (rec.deletedAtMs != null) return Outcome.OK
        val client = g.bridge(s)
        var row: SummaryEntity? = null
        try {
            if (!client.isConfigured) throw BridgeException.NotConfigured()
            g.recordings.transition(rec.id, RecordingState.SUMMARIZING, "요약 중") ?: return Outcome.OK
            val settings = if (rec.summaryTemplate.requiresNewBridge || s.defaultTemplate.requiresNewBridge) s else {
                val caps = runCatching { client.health().capabilities }.getOrDefault(s.bridgeCapabilities)
                if (caps != s.bridgeCapabilities) g.settings.setBridgeCapabilities(s, caps)
                s.copy(bridgeCapabilities = caps)
            }
            val verified = verifyTemplates(settings, rec.summaryTemplate) {
                client.health().capabilities.also { g.settings.setBridgeCapabilities(s, it) }
            }
            if (verified == null) {
                val reason = "PC 브리지가 선택한 템플릿을 지원하지 않습니다. 업데이트하거나 다른 템플릿을 선택해 주세요."
                g.recordings.transition(rec.id, RecordingState.NEEDS_ACTION, reason)
                Notifications.needsAction(applicationContext, rec.id, "요약 조치 필요 · ${rec.displayName}", reason)
                return Outcome.OK
            }
            val source = rec.sourceId?.let { g.db.watchSources().get(it) }
            val templates = customs()
            val choice = SummaryPlanner.resolve(rec, source, verified) { templates[it] }
            row = g.summaries.request(rec.id, choice, rec.summaryProvider, rec.includeMindmap)
            val built = buildRequest(rec, row, choice, verified)
            if (!g.settings.current().sameBridge(s)) {
                g.recordings.transition(rec.id, RecordingState.SUMMARY_PENDING, "브리지 변경 · 요약 대기 중")
                g.summaries.fail(row.id, "브리지 변경 · 요약 대기 중", pending = true)
                return Outcome.RETRY
            }
            g.summaries.markRunning(row.id, built.request.idempotencyKey)
            val out = client.summarize(built.request) { jobId ->
                g.recordings.update(rec.id) { it.copy(bridgeJobId = jobId) }
                g.summaries.setJob(row.id, jobId)
            }
            val fallback = if (rec.source == RecordingSource.CALL) RecordingType.CALL else RecordingType.MEMO
            val result = SummaryParser.parse(out, if (choice.custom != null) RecordingType.CUSTOM else fallback, rec.durationMs, built.maxU)
            // Deleted meanwhile (tombstone) → dropped in the transaction, and nobody gets notified about it.
            val saved = g.summaries.saveResult(row.id, result, null, rec.transcriptRev, built.notesHash, primaryFlow = true, requested = built.requested)
            if (saved != null) Notifications.summaryDone(applicationContext, rec.id, result.copy(title = saved.title ?: result.title))
            return Outcome.OK
        } catch (e: CancellationException) {
            // Worker stopped (e.g. 10-minute limit): put it back in the queue; the bridge job keeps its key.
            withContext(NonCancellable) {
                g.recordings.transition(rec.id, RecordingState.SUMMARY_PENDING, "요약 대기 중")
                row?.let { g.summaries.fail(it.id, "요약 대기 중", pending = true) }
            }
            throw e
        } catch (e: BridgeException.WifiOnlyHold) {
            // The client's last-moment gate (latest settings + network) refused the POST: nothing left the phone.
            withContext(NonCancellable) {
                g.recordings.transition(rec.id, RecordingState.SUMMARY_PENDING, "요약 대기 중")
                row?.let { g.summaries.restore(it) }
            }
            return Outcome.WIFI
        } catch (e: Exception) {
            val d = SummaryFailurePolicy.decide(e)
            val moved = g.recordings.transition(rec.id, d.state, d.reasonKo)
            row?.let { g.summaries.fail(it.id, d.reasonKo, pending = d.state == RecordingState.SUMMARY_PENDING) }
            if (d.notifyUser && moved != null) Notifications.needsAction(applicationContext, rec.id, "요약 조치 필요 · ${rec.displayName}", d.reasonKo)
            return when {
                e is BridgeException.Offline -> Outcome.OFFLINE
                d.autoRetry -> Outcome.RETRY
                else -> Outcome.OK
            }
        }
    }

    /**
     * Another template / a re-generation for a finished recording. The recording state never changes; a failure keeps
     * the previous result (chip shows 대기/실패), it never makes the recording "조치 필요".
     */
    private suspend fun summarizeExtra(rec: RecordingEntity, row: SummaryEntity, s: AppSettings): Outcome {
        val client = g.bridge(s)
        try {
            if (!client.isConfigured) throw BridgeException.NotConfigured()
            val caps = runCatching { client.health().capabilities.also { g.settings.setBridgeCapabilities(s, it) } }
                .getOrElse { if (it is BridgeException.Offline) throw it else s.bridgeCapabilities }
            val verified = s.copy(bridgeCapabilities = caps)
            val templates = customs()
            val choice = SummaryPlanner.forKey(row.templateKey, caps) { templates[it] }
            if (choice == null) {
                g.summaries.fail(row.id, "PC 브리지 업데이트 필요 또는 삭제된 템플릿", pending = false)
                return Outcome.OK
            }
            val built = buildRequest(rec, row, choice, verified)
            g.summaries.markRunning(row.id, built.request.idempotencyKey) ?: return Outcome.OK
            val out = client.summarize(built.request) { jobId -> g.summaries.setJob(row.id, jobId) }
            val fallback = if (choice.custom != null) RecordingType.CUSTOM else if (rec.source == RecordingSource.CALL) RecordingType.CALL else RecordingType.MEMO
            val result = SummaryParser.parse(out, fallback, rec.durationMs, built.maxU)
            g.summaries.saveResult(row.id, result, null, rec.transcriptRev, built.notesHash, primaryFlow = false)
            return Outcome.OK
        } catch (e: CancellationException) {
            withContext(NonCancellable) { g.summaries.fail(row.id, "요약 대기 중", pending = true) }
            throw e
        } catch (e: BridgeException.WifiOnlyHold) {
            withContext(NonCancellable) { g.summaries.restore(row) } // W5: rate-limit marker and time kept
            return Outcome.WIFI
        } catch (e: Exception) {
            val d = SummaryFailurePolicy.decide(e)
            if (e is BridgeException.Api && e.code == io.github.stopthinkingman.kirok.network.bridge.BridgeErrorCodes.RATE_LIMITED) {
                // Retried once an hour later, then FAILED (manual retry on the chip).
                val cur = g.summaries.get(row.id) ?: return Outcome.OK
                val again = !io.github.stopthinkingman.kirok.data.summaries.AutoRules.extraRateLimited(cur)
                g.summaries.fail(row.id, if (again) io.github.stopthinkingman.kirok.data.summaries.AutoRules.RATE_LIMITED_REASON else io.github.stopthinkingman.kirok.data.summaries.AutoRules.RATE_LIMITED_FAILED, pending = again)
                return if (again) Outcome.RETRY else Outcome.OK
            }
            g.summaries.fail(row.id, d.reasonKo, pending = d.state == RecordingState.SUMMARY_PENDING)
            return when {
                e is BridgeException.Offline -> Outcome.OFFLINE
                d.autoRetry -> Outcome.RETRY
                else -> Outcome.OK
            }
        }
    }

    private class Built(val request: SummaryRequest, val maxU: Int?, val notesHash: String?, val requested: Map<String, String>)

    private suspend fun buildRequest(rec: RecordingEntity, row: SummaryEntity, choice: SummaryPlanner.Choice, s: AppSettings): Built {
        val users = io.github.stopthinkingman.kirok.data.summaries.VoiceLabelPolicy.locked(g.db.speakerAliases().list(rec.id))
        val caps = s.bridgeCapabilities
        val parsed = rec.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
        val effective = parsed?.let { EffectiveTranscript.build(it, g.db.transcriptEdits().list(rec.id)) }
        val active = EffectiveTranscript.speakers(effective.orEmpty())
        val aliases = SpeakerLabels.names(parsed?.speakers.orEmpty() + active, users)
        // String IDs must match the transcript. Translate them back to stable raw IDs only on receipt.
        val requested = SpeakerLabels.requested(active, aliases, users.keys, caps.speakerLabels)
        val numbered = caps.evidence && parsed != null && parsed.words.isNotEmpty()
        val transcript = effective?.let { EffectiveTranscript.format(it, aliases, numbered = numbered) } ?: rec.transcriptText.orEmpty()
        val includeMindmap = caps.mindmap && row.includeMindmap != false && choice.custom?.includeMindmap != false
        val notes = if (caps.notes) SummaryPlanner.notes(g.db.moments().list(rec.id), rec.userNote) else emptyList()
        // §6.6: pinned first, then terms that actually occur in this transcript (deterministic: part of the key).
        val glossary = if (caps.glossary) io.github.stopthinkingman.kirok.data.glossary.GlossaryRules.forBridge(g.glossary.all(), transcript) else emptyList()
        val language = io.github.stopthinkingman.kirok.data.summaries.AutoRules.language(choice.custom?.language, s.summaryLanguage, caps)
        val speakers = effective?.let { EffectiveTranscript.speakers(it) }?.map { SpeakerLabels.display(it, aliases) }.orEmpty()
        val base = SummaryRequest(
            idempotencyKey = "",
            provider = row.requestedProvider.orEmpty(),
            fallbackOrder = emptyList(),
            template = choice.wire,
            transcript = transcript,
            meta = rec.summaryMeta(speakers).copy(counterparty = rec.counterpart?.trim()?.takeIf {
                requested.isNotEmpty() && it.isNotBlank() && !it.matches(Regex("[+0-9 ()-]+"))
            }),
            speakerIds = requested.keys.toList().takeIf { it.isNotEmpty() },
            autoIncludeInterview = true.takeIf { caps.autoInterview && choice.wire == RecordingType.AUTO.wire },
            includeMindmap = if (includeMindmap) true else null,
            customTemplate = choice.custom?.let(SummaryPlanner::customWire),
            language = language,
            notes = notes.takeIf { it.isNotEmpty() },
            glossary = glossary.takeIf { it.isNotEmpty() },
            includeEvidence = if (numbered) true else null,
            recordingId = rec.audioSha256?.takeIf { it.isNotBlank() } ?: rec.id.toString(),
            noSink = rec.id.toString() in s.noSinkIds,
        )
        val audioSha = rec.audioSha256 ?: Hashing.sha256Hex(rec.transcriptText.orEmpty())
        val request = base.copy(idempotencyKey = SummaryPlanner.requestKey(audioSha, base))
        return Built(request, if (numbered) effective!!.lastIndex else null, if (caps.notes) SummaryPlanner.notesHash(notes) else null, requested)
    }

    companion object {
        const val STALE_SUMMARIZING_MS = 15 * 60 * 1000L
    }
}

internal fun RecordingEntity.summaryMeta(speakerNames: List<String>): SummaryMeta {
    // Older rows may have been saved as VOICE before call folders took precedence.
    val isCall = source == RecordingSource.CALL || relativePath?.let(RecorderFilenameParser::isCallFolder) == true
    return SummaryMeta(
        titleHint = counterpart?.let { "${it}와(과)의 통화" } ?: displayName,
        folderType = if (isCall) "call" else "voice",
        durationSec = durationMs / 1000.0,
        recordedAt = recordedAtMs?.let { Instant.ofEpochMilli(it).toString() },
        speakers = speakerNames,
    )
}
