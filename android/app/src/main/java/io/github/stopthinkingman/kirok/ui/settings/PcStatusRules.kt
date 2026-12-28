package io.github.stopthinkingman.kirok.ui.settings

import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.ProviderStatus

/** What the "구독 CLI 상태" card shows and may change (unit-tested). */
object PcStatusRules {
    const val SINKS_OFF = "PC 자동 저장 꺼짐 · PC 설정에서 켤 수 있습니다"

    private val SINK_LABELS = mapOf("markdown" to "Markdown", "notion" to "Notion")

    /** Destinations are named only when the app has a label for them; any other name a bridge sends is not shown. */
    fun sinksLine(sinks: List<String>): String {
        if (sinks.isEmpty()) return SINKS_OFF
        val known = sinks.mapNotNull { SINK_LABELS[it.lowercase()] }.distinct()
        val other = hasOther(sinks)
        return when {
            known.isEmpty() -> "PC에 설정한 다른 도구에 자동 저장 중"
            other -> "PC가 요약을 ${known.joinToString(", ")} 등에 자동 저장 중"
            else -> "PC가 요약을 ${known.joinToString(", ")}에 자동 저장 중"
        }
    }

    /** Shown while a destination without a label is on: what it does with the content is up to that tool. */
    fun sinksNote(sinks: List<String>): String? =
        if (hasOther(sinks)) "PC에 설정한 다른 도구에 저장한 내용은 그 도구가 외부 AI 서비스로 보낼 수 있습니다." else null

    private fun hasOther(sinks: List<String>) = sinks.any { it.lowercase() !in SINK_LABELS }

    /** All that is said about a CLI beside its name; its version stays on the PC. */
    fun statusLine(p: ProviderStatus): String = when {
        !p.installed -> "설치되지 않음"
        !p.enabled -> "꺼짐"
        p.loggedIn == false -> "로그인 필요"
        p.loggedIn == true -> "로그인됨"
        else -> "설치됨 · 로그인 확인 안 됨"
    }

    /** The CLIs in the order they are tried; those outside the order come last and cannot be moved. */
    fun sorted(providers: List<ProviderStatus>, order: List<String>): List<ProviderStatus> =
        providers.sortedBy { p -> order.indexOf(p.name).let { if (it < 0) Int.MAX_VALUE else it } }

    /** The arrows need a bridge that can save the order and at least two CLIs in it. */
    fun canReorder(supported: Boolean, order: List<String>): Boolean = supported && order.distinct().size > 1

    /** [name] moved one place up or down, or null when it cannot go further. */
    fun moved(order: List<String>, name: String, up: Boolean): List<String>? {
        val list = order.distinct().toMutableList()
        val from = list.indexOf(name)
        val to = if (up) from - 1 else from + 1
        if (from < 0 || to !in list.indices) return null
        list[from] = list[to].also { list[to] = name }
        return list
    }

    fun footer(canReorder: Boolean): String =
        "공식 CLI를 실행하며 로그인 정보는 읽지 않습니다. 서비스 약관과 사용량 한도는 내 계정에 적용됩니다. " +
            if (canReorder) "순서는 여기서 바꿀 수 있고, 사용 여부는 PC 설정 파일에서 바꿉니다."
            else "순서와 사용 여부는 PC 설정 파일에서만 바꿀 수 있습니다."

    fun orderError(e: Exception): String = when {
        e is BridgeException.WifiOnlyHold -> "Wi‑Fi에 연결한 뒤 순서를 바꿔 주세요"
        e is BridgeException.Offline -> "PC에 연결할 수 없어 순서가 바뀌었는지 확인하지 못했습니다 · 다시 확인을 눌러 주세요"
        e is BridgeException.Unauthorized -> "PC 연결 정보가 맞지 않아 순서를 바꾸지 못했습니다 · 브리지를 다시 연결해 주세요"
        e is BridgeException.Api && e.code == "config_changed" -> "PC 설정 파일이 바뀌어 순서를 바꾸지 못했습니다 · PC 브리지를 다시 시작해 주세요"
        e is BridgeException.Api && e.code == "save_failed" -> "PC가 설정 파일에 저장하지 못해 순서를 바꾸지 못했습니다"
        else -> "순서를 바꾸지 못했습니다 · 다시 확인을 눌러 주세요"
    }

    /** [order] is what to show from now on; [error] is null when the bridge saved it. */
    data class OrderResult(val order: List<String>, val error: String?)

    /** Success shows the order the bridge answered with, a failure the one before. */
    suspend fun saveOrder(before: List<String>, wanted: List<String>, put: suspend (List<String>) -> List<String>): OrderResult = try {
        OrderResult(put(wanted), null)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        OrderResult(before, orderError(e))
    }
}
