package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportDomain
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.data.budget.NetworkHold
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.db.QueueRow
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
import io.github.stopthinkingman.kirok.data.summaries.SummaryBackoff
import io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner
import io.github.stopthinkingman.kirok.data.summaries.SummaryStart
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
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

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
 * When the bridge itself refuses (busy, rate limit, 5xx) the pass stops and all of these wait for the stored
 * [io.github.stopthinkingman.kirok.data.summaries.SummaryHold]; only the user's own retry goes through ([SummaryPass]).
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
        val targets: List<QueueRow> = if (id > 0) listOfNotNull(g.recordings.get(id))
        else g.recordings.inStates(RecordingState.TRANSCRIBED, RecordingState.SUMMARY_PENDING)
        val report = SummaryPass(
            now = System::currentTimeMillis,
            hold = g.settings::summaryHold,
            updateHold = g.settings::updateSummaryHold,
            consent = { g.settings.current().consentGiven },
            wifiOk = { bridgeAllowed(g.settings.current()) },
        ).run(
            manual = id > 0 && inputData.getBoolean(WorkScheduler.KEY_MANUAL, false),
            // Ids only: the rows with their bodies are read one at a time, when their turn comes.
            primaries = g.separation.summaries.notHeld(targets.filter { it.hasTranscript && it.state in SummaryStart.WAITING }.map { it.id }) { it },
            sendPrimary = { summarizePrimary(it, g.settings.current()) },
            // Additional summaries of finished recordings (chips), oldest first.
            extras = { g.summaries.pending() },
            extraWaitMs = { row -> io.github.stopthinkingman.kirok.data.summaries.AutoRules.extraWaitMs(row, now) },
            sendExtra = { row ->
                val rec = g.recordings.get(row.recordingId)
                if (rec == null || rec.deletedAtMs != null || rec.state != RecordingState.DONE || rec.transcriptText == null) SendOutcome.Skipped
                else if (id > 0 && rec.id != id && targets.any { it.id == id }) SendOutcome.Skipped
                else summarizeExtra(rec, row, g.settings.current())
            },
        )
        for (wake in NetworkHold.afterSummaryPass(report.retryInMs != null, report.wifiWait)) when (wake) {
            NetworkHold.Wake.SUMMARY_RETRY -> WorkScheduler.scheduleSummaryRetry(applicationContext, report.retryInMs ?: 0)
            NetworkHold.Wake.SUMMARY_WIFI -> WorkScheduler.scheduleSummarizeOnWifi(applicationContext)
            else -> Unit
        }
        if (report.resumeOthers) WorkScheduler.enqueueSummarizePending(applicationContext)
        // §6.1 트리거: a finished recording is backed up (debounced 2 min, KEEP).
        if (report.primaryDone) WorkScheduler.backupIfActive(applicationContext, g.settings.current())
        return Result.success()
    }

    private fun bridgeAllowed(s: AppSettings) = UploadPolicy.bridgeAllowed(NetworkGate.route(applicationContext), s.wifiOnly)

    private fun retryOutcome(e: Exception, autoRetry: Boolean): SendOutcome = when {
        e is BridgeException.Offline -> SendOutcome.Offline
        !autoRetry -> SendOutcome.Skipped
        SummaryBackoff.bridgeWide(e) -> SendOutcome.BridgeStop((e as? BridgeException.Api)?.retryAfterSec, slow = SummaryBackoff.needsPc(e))
        else -> SendOutcome.Retry
    }

    private suspend fun customs(): Map<Long, io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity> =
        g.db.summaryTemplates().active().associateBy { it.id }

    /** The recording's own summary: v2 state machine + projection. */
    private suspend fun summarizePrimary(id: Long, s: AppSettings): SendOutcome {
        var rec = g.recordings.get(id) ?: return SendOutcome.Skipped
        if (rec.deletedAtMs != null) return SendOutcome.Skipped
        val client = g.bridge(s)
        var row: SummaryEntity? = null
        try {
            if (!client.isConfigured) throw BridgeException.NotConfigured()
            // A summary waiting for its speakers is left alone, whoever woke this pass. Nothing is written to the row.
            // The row is taken as it is now: it may have got its speakers since the list was read.
            rec = g.separation.summaries.startUnlessHeld(id) {
                g.recordings.transition(id, RecordingState.SUMMARIZING, "요약 중")
            } ?: return SendOutcome.Skipped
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
                return SendOutcome.Skipped
            }
            val source = rec.sourceId?.let { g.db.watchSources().get(it) }
            val templates = customs()
            val choice = SummaryPlanner.resolve(rec, source, verified) { templates[it] }
            row = g.summaries.request(rec.id, choice, rec.summaryProvider, rec.includeMindmap)
            val built = buildRequest(rec, row, choice, verified)
            if (!g.settings.current().sameBridge(s)) {
                g.recordings.transition(rec.id, RecordingState.SUMMARY_PENDING, "브리지 변경 · 요약 대기 중")
                g.summaries.fail(row.id, "브리지 변경 · 요약 대기 중", pending = true)
                return SendOutcome.Retry
            }
            g.summaries.markRunning(row.id, built.request.idempotencyKey)
            val out = client.summarize(built.request) { jobId ->
                g.recordings.update(rec.id) { it.copy(bridgeJobId = jobId) }
                g.summaries.setJob(row.id, jobId)
            }
            val fallback = if (rec.source == RecordingSource.CALL) RecordingType.CALL else RecordingType.MEMO
            val result = SummaryParser.parse(out, if (choice.custom != null) RecordingType.CUSTOM else fallback, rec.durationMs, built.maxU)
            // Deleted meanwhile (tombstone) → dropped in the transaction, and nobody gets notified about it.
            val saved = g.summaries.saveResult(row.id, result, null, rec.transcriptRev, built.notesHash, primaryFlow = true, requested = built.requested, sentStarts = built.starts)
            if (saved != null) notePcSave(rec, built, verified, primary = true)
            if (saved != null) Notifications.summaryDone(applicationContext, rec.id, result.copy(title = saved.title ?: result.title))
            ErrorReporter.settled(ErrorReporter.Repeating.RECORDING, rec.id)
            return SendOutcome.Sent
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
            return SendOutcome.Wifi
        } catch (e: Exception) {
            val d = SummaryFailurePolicy.decide(e)
            val moved = g.recordings.transition(rec.id, d.state, d.reasonKo)
            row?.let { g.summaries.fail(it.id, d.reasonKo, pending = d.state == RecordingState.SUMMARY_PENDING) }
            reportFailure(e, ended = d.state != RecordingState.SUMMARY_PENDING, ErrorReporter.Repeating.RECORDING, rec.id)
            // Of a PC that needs its user once, not at every try.
            val told = SummaryBackoff.needsPc(e) && g.settings.summaryHold().slow
            if (d.notifyUser && moved != null && !told) Notifications.needsAction(applicationContext, rec.id, "요약 조치 필요 · ${rec.displayName}", d.reasonKo)
            return retryOutcome(e, d.autoRetry)
        }
    }

    /**
     * Another template / a re-generation for a finished recording. The recording state never changes; a failure keeps
     * the previous result (chip shows 대기/실패), it never makes the recording "조치 필요".
     */
    private suspend fun summarizeExtra(rec: RecordingEntity, row: SummaryEntity, s: AppSettings): SendOutcome {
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
                return SendOutcome.Skipped
            }
            val built = buildRequest(rec, row, choice, verified)
            g.summaries.markRunning(row.id, built.request.idempotencyKey) ?: return SendOutcome.Skipped
            val out = client.summarize(built.request) { jobId -> g.summaries.setJob(row.id, jobId) }
            val fallback = if (choice.custom != null) RecordingType.CUSTOM else if (rec.source == RecordingSource.CALL) RecordingType.CALL else RecordingType.MEMO
            val result = SummaryParser.parse(out, fallback, rec.durationMs, built.maxU)
            val saved = g.summaries.saveResult(row.id, result, null, rec.transcriptRev, built.notesHash, primaryFlow = false, sentStarts = built.starts)
            if (saved != null) notePcSave(rec, built, verified, primary = row.isPrimary)
            ErrorReporter.settled(ErrorReporter.Repeating.SUMMARY, row.id)
            return SendOutcome.Sent
        } catch (e: CancellationException) {
            withContext(NonCancellable) { g.summaries.fail(row.id, "요약 대기 중", pending = true) }
            throw e
        } catch (e: BridgeException.WifiOnlyHold) {
            withContext(NonCancellable) { g.summaries.restore(row) } // W5: rate-limit marker and time kept
            return SendOutcome.Wifi
        } catch (e: Exception) {
            val d = SummaryFailurePolicy.decide(e)
            if (e is BridgeException.Api && e.code == io.github.stopthinkingman.kirok.network.bridge.BridgeErrorCodes.RATE_LIMITED) {
                // Retried once an hour later, then FAILED (manual retry on the chip).
                val cur = g.summaries.get(row.id) ?: return SendOutcome.Skipped
                val again = !io.github.stopthinkingman.kirok.data.summaries.AutoRules.extraRateLimited(cur)
                g.summaries.fail(row.id, if (again) io.github.stopthinkingman.kirok.data.summaries.AutoRules.RATE_LIMITED_REASON else io.github.stopthinkingman.kirok.data.summaries.AutoRules.RATE_LIMITED_FAILED, pending = again)
                return SendOutcome.BridgeStop(e.retryAfterSec)
            }
            g.summaries.fail(row.id, d.reasonKo, pending = d.state == RecordingState.SUMMARY_PENDING)
            reportFailure(e, ended = d.state != RecordingState.SUMMARY_PENDING, ErrorReporter.Repeating.SUMMARY, row.id)
            return retryOutcome(e, d.autoRetry)
        }
    }

    /** A failure that is tried again on its own never ends, so the reporter counts those of one summary. */
    private fun reportFailure(e: Exception, ended: Boolean, part: ErrorReporter.Repeating, id: Long) {
        val f = ReportCodes.bridge(e)
        if (ended) {
            ErrorReporter.report(ReportDomain.SUMMARY, f.code, f.httpStatus, e)
            ErrorReporter.settled(part, id)
        } else ErrorReporter.reportRepeated(part, id, ReportDomain.SUMMARY, f.code, f.httpStatus, e)
    }

    /** The bridge saves a finished summary by itself; [io.github.stopthinkingman.kirok.data.summaries.PcResend] needs to know which. */
    private suspend fun notePcSave(rec: RecordingEntity, built: Built, s: AppSettings, primary: Boolean) {
        if (built.request.noSink || s.bridgeCapabilities.sinks.isEmpty()) return
        g.settings.setPcSaved(rec.id, true)
        // The speakers came while this summary was being made. Another template brings nothing new to the PC's file.
        if (primary && io.github.stopthinkingman.kirok.data.summaries.PcResend.due(g, rec.id)) WorkScheduler.resendToPc(applicationContext, rec.id)
    }

    private class Built(val request: SummaryRequest, val maxU: Int?, val starts: List<Int>?, val notesHash: String?, val requested: Map<String, String>)

    private suspend fun buildRequest(rec: RecordingEntity, row: SummaryEntity, choice: SummaryPlanner.Choice, s: AppSettings): Built {
        val users = io.github.stopthinkingman.kirok.data.summaries.VoiceLabelPolicy.locked(g.db.speakerAliases().list(rec.id))
        val caps = s.bridgeCapabilities
        val parsed = rec.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
        val effective = parsed?.let { EffectiveTranscript.build(it, g.db.transcriptEdits().list(rec.id)) }
        val active = EffectiveTranscript.speakers(effective.orEmpty())
        val aliases = EffectiveTranscript.names(effective.orEmpty(), users)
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
        ).withEvents(caps, rec.recordedAtMs)
        val audioSha = rec.audioSha256 ?: Hashing.sha256Hex(rec.transcriptText.orEmpty())
        val request = base.copy(idempotencyKey = SummaryPlanner.requestKey(audioSha, base))
        return Built(request, if (numbered) effective!!.lastIndex else null, if (numbered) effective!!.map { it.wordStart } else null, if (caps.notes) SummaryPlanner.notesHash(notes) else null, requested)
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

/**
 * Asks for the appointments when the bridge knows them (0.8.0), with the recording's time in the phone's own zone:
 * "tomorrow" is a day of the place, not of UTC. Any other bridge gets the same bytes, and so the same key, as before.
 */
internal fun SummaryRequest.withEvents(caps: BridgeCapabilities, recordedAtMs: Long?, zone: ZoneId = ZoneId.systemDefault()): SummaryRequest =
    if (!caps.events) this
    else copy(includeEvents = true, meta = meta.copy(recordedAt = recordedAtMs?.let { LOCAL_TIME.format(Instant.ofEpochMilli(it).atZone(zone)) }))

private val LOCAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx", Locale.ROOT)
