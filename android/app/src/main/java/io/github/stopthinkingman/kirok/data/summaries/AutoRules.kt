package io.github.stopthinkingman.kirok.data.summaries

import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * An automatic-generation rule (§6.9): extra summary templates created when a recording finishes transcribing.
 * [sinceMs] = when the rule was saved; recordings transcribed before it are never touched (no back-fill).
 */
@Serializable
data class AutoRule(val keys: List<String> = emptyList(), val sinceMs: Long = 0)

/** Why a rule entry is skipped (shown on the folder card). */
enum class RuleIssue(val ko: String) { DELETED("삭제된 템플릿"), NEEDS_BRIDGE("브리지 업데이트 필요") }

object AutoRules {
    const val MAX_FOLDER_EXTRA = 2
    const val MAX_GLOBAL_EXTRA = 1
    /** Primary + extras created automatically per recording (separate from the 8-tab cap). */
    const val MAX_AUTO = 3
    /** A rate-limited extra summary is retried once, an hour later; then it stays FAILED (manual retry on the chip). */
    const val EXTRA_RETRY_DELAY_MS = 60 * 60 * 1000L
    private val json = Json { ignoreUnknownKeys = true }

    /** `watch_sources.extraTemplateKeys` / DataStore value. Garbage or empty → no rule. */
    fun decode(raw: String?): AutoRule? =
        raw?.takeIf { it.isNotBlank() }?.let { runCatching { json.decodeFromString(AutoRule.serializer(), it) }.getOrNull() }
            ?.takeIf { it.keys.isNotEmpty() }

    /** Saving starts the rule now; an unchanged key list keeps its original start (editing never back-fills). */
    fun encode(keys: List<String>, max: Int, previous: AutoRule?, nowMs: Long): String? {
        val clean = keys.filter { TemplateKey.parse(it) != null }.distinct().take(max)
        if (clean.isEmpty()) return null
        val since = if (previous != null && previous.keys == clean) previous.sinceMs else nowMs
        return json.encodeToString(AutoRule.serializer(), AutoRule(clean, since))
    }

    /** The rule governing a recording: its folder's own extras, else the global rule (in-app recordings, imports). */
    fun ruleFor(source: WatchSourceEntity?, global: AutoRule?): AutoRule? =
        decode(source?.extraTemplateKeys)?.let { it.copy(keys = it.keys.take(MAX_FOLDER_EXTRA)) }
            ?: global?.let { it.copy(keys = it.keys.take(MAX_GLOBAL_EXTRA)) }

    fun issue(key: String, caps: BridgeCapabilities, customOf: (Long) -> SummaryTemplateEntity?): RuleIssue? =
        when (val k = TemplateKey.parse(key)) {
            is TemplateKey.Builtin -> if (k.type.requiresNewBridge && !caps.supportsTemplate(k.type.wire)) RuleIssue.NEEDS_BRIDGE else null
            is TemplateKey.Custom -> when {
                customOf(k.id)?.takeIf { it.deletedAtMs == null } == null -> RuleIssue.DELETED
                !caps.customTemplate -> RuleIssue.NEEDS_BRIDGE
                else -> null
            }
            null -> RuleIssue.DELETED
        }

    /**
     * Extra summaries to create right after transcription (§6.9). Only when the recording was transcribed at/after
     * the rule was saved; the primary key and duplicates are dropped; deleted / unsupported templates are skipped;
     * at most [MAX_AUTO] - 1 extras.
     */
    fun extras(
        rule: AutoRule?, primaryKey: String, transcribedAtMs: Long, caps: BridgeCapabilities, customOf: (Long) -> SummaryTemplateEntity?,
    ): List<SummaryPlanner.Choice> {
        if (rule == null || transcribedAtMs < rule.sinceMs) return emptyList()
        return rule.keys.asSequence()
            .filter { it != primaryKey && it != AUTO_KEY && issue(it, caps, customOf) == null }
            .distinct()
            .mapNotNull { SummaryPlanner.forKey(it, caps, customOf) }
            .filter { it.key != primaryKey }
            .take(MAX_AUTO - 1).toList()
    }

    /** "녹음 1건마다 PC 구독 AI를 N회 사용합니다". */
    fun usesPerRecording(rule: AutoRule?, caps: BridgeCapabilities, customOf: (Long) -> SummaryTemplateEntity?): Int =
        1 + (rule?.keys.orEmpty().count { it != AUTO_KEY && issue(it, caps, customOf) == null }).coerceAtMost(MAX_AUTO - 1)

    /**
     * Rate-limited extra: back to PENDING the first time (not before [EXTRA_RETRY_DELAY_MS]), FAILED afterwards so
     * it never competes with new recordings' primary summaries.
     */
    fun extraRateLimited(row: SummaryEntity): Boolean = row.stateReason == RATE_LIMITED_REASON

    /** Final rate-limit failure (no automatic retry any more: retry from the chip). */
    const val RATE_LIMITED_FAILED = "구독 사용량 한도로 추가 요약을 만들지 못했습니다 · 탭해서 다시 시도"

    /** `auto` resolves into a concrete type and would merge into the primary's chip: never an extra. */
    val AUTO_KEY = TemplateKey.of(io.github.stopthinkingman.kirok.data.model.RecordingType.AUTO).key

    fun extraWaiting(row: SummaryEntity, nowMs: Long): Boolean =
        row.stateReason == RATE_LIMITED_REASON && nowMs - row.updatedAtMs < EXTRA_RETRY_DELAY_MS

    /** Rest of [extraWaiting]'s wait; null = not waiting. */
    fun extraWaitMs(row: SummaryEntity, nowMs: Long): Long? =
        if (extraWaiting(row, nowMs)) (row.updatedAtMs + EXTRA_RETRY_DELAY_MS - nowMs).coerceIn(0, EXTRA_RETRY_DELAY_MS) else null

    const val RATE_LIMITED_REASON = "구독 사용량 한도 · 1시간 뒤 한 번 더 시도합니다"

    /** Summary language (§6.9): the template's own language wins, then the global setting; only with bridge support. */
    fun language(templateLanguage: String?, global: String, caps: BridgeCapabilities): String? =
        if (!caps.summaryLanguage) null else templateLanguage?.takeIf { it.isNotBlank() } ?: global.takeIf { it.isNotBlank() }
}
