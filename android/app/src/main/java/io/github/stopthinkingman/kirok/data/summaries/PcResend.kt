package io.github.stopthinkingman.kirok.data.summaries

import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.worker.summaryMeta

/**
 * When speakers arrive after the summary has gone to the PC, the PC's file is brought up to date once. Only a recording
 * the PC was asked to save before, and still may save. The bridge delivers the stored result: no new summary, no cost.
 */
object PcResend {
    /**
     * [saved]: this app asked the PC to save it ([io.github.stopthinkingman.kirok.data.prefs.SettingsRepository.pcSavedIds]).
     * Calls are left to the user: the app cannot see whether the PC took one, and must not send one for the first time.
     */
    fun wanted(saved: Boolean, excluded: Boolean, call: Boolean, sinks: Boolean, summaryRev: Int?, speakersRev: Int?): Boolean =
        saved && !excluded && !call && sinks && summaryRev != null && speakersRev != null && summaryRev < speakersRev

    suspend fun due(g: AppGraph, id: Long): Boolean {
        val rec = g.recordings.get(id)?.takeIf { it.deletedAtMs == null } ?: return false
        val s = g.settings.current()
        return wanted(
            saved = id in g.settings.pcSavedIds(),
            excluded = id.toString() in s.noSinkIds,
            call = isCall(rec),
            sinks = s.bridgeConfigured && s.consentGiven && s.bridgeCapabilities.sinks.isNotEmpty(),
            summaryRev = g.summaries.list(id).firstOrNull { it.isPrimary && it.resultJson != null }?.inputRev,
            speakersRev = g.separation.jobs.get(id)?.speakersRev,
        )
    }

    fun isCall(rec: io.github.stopthinkingman.kirok.data.db.RecordingEntity): Boolean =
        rec.summaryMeta(emptyList()).folderType == "call" || rec.type == io.github.stopthinkingman.kirok.data.model.RecordingType.CALL
}
