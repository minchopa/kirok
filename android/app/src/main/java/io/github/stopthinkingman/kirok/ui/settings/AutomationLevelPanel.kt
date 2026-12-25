package io.github.stopthinkingman.kirok.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.ui.theme.Gt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** How much a tool on the PC may start by itself. The PC keeps the value; the app only shows and changes it (unit-tested). */
object AutomationLevels {
    data class Level(val value: Int, val title: String, val about: String)

    val all = listOf(
        Level(1, "추천만", "스스로 시작하지 않고 할 일을 추천하거나 물어봅니다"),
        Level(2, "조사와 초안", "공개 웹 조사와 글 초안만 스스로 시작합니다"),
        Level(3, "내 PC 작업까지", "PC에 있는 문서와 코드로 하는 일도 스스로 시작합니다"),
    )
    const val FOOTER = "어느 단계든 외부 발송, 예약, 결제, 삭제, 배포는 먼저 물어봅니다. 바꾸면 PC에 바로 저장됩니다."

    fun error(e: Exception, saving: Boolean): String = when {
        e is BridgeException.WifiOnlyHold -> "Wi‑Fi에 연결한 뒤 바꿔 주세요"
        e is BridgeException.Unauthorized -> "PC 연결 정보가 맞지 않습니다 · 브리지를 다시 연결해 주세요"
        e is BridgeException.Api && e.code == "level_failed" -> "PC의 자동 처리 도구가 응답하지 않습니다 · PC 설정을 확인해 주세요"
        e is BridgeException.Offline && saving -> "PC에 연결할 수 없어 바뀌었는지 확인하지 못했습니다"
        e is BridgeException.Offline -> "PC에 연결할 수 없습니다 · PC와 Tailscale을 확인해 주세요"
        saving -> "바꾸지 못했습니다"
        else -> "지금 단계를 확인하지 못했습니다"
    }

    /** [level] is what the PC is known to use; null = not known, so nothing is shown as chosen. */
    data class Result(val level: Int?, val error: String?)

    suspend fun load(get: suspend () -> Int): Result = try {
        Result(get(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result(null, error(e, saving = false))
    }

    /** After a failure that may have come too late to stop the change, the level is not known any more. */
    suspend fun save(before: Int?, wanted: Int, put: suspend (Int) -> Int): Result = try {
        Result(put(wanted), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val untouched = e is BridgeException.WifiOnlyHold || e is BridgeException.Unauthorized
        Result(before.takeIf { untouched }, error(e, saving = true))
    }
}

/** Settings > PC 브리지, only when the bridge has such a tool. */
@Composable
internal fun AutomationLevelGroup(s: AppSettings) {
    if (!s.bridgeConfigured || !s.bridgeCapabilities.automationLevel) return
    val g = LocalContext.current.graph
    val scope = rememberCoroutineScope()
    var shown by remember(s.bridgeUrl, s.bridgeToken) { mutableStateOf(AutomationLevels.Result(null, null)) }
    var busy by remember(s.bridgeUrl, s.bridgeToken) { mutableStateOf(true) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(s.bridgeUrl, s.bridgeToken, tick) {
        busy = true
        shown = AutomationLevels.load { g.bridgeProbe(s.bridgeUrl, s.bridgeToken).automationLevel() }
        busy = false
    }
    fun choose(level: Int) {
        if (busy || level == shown.level) return
        busy = true
        scope.launch {
            try {
                shown = AutomationLevels.save(shown.level, level) { g.bridgeProbe(s.bridgeUrl, s.bridgeToken, g::bridgeSendAllowed).setAutomationLevel(it) }
            } finally {
                busy = false
            }
        }
    }
    SettingsGroup(header = "PC 자동 처리", footer = AutomationLevels.FOOTER) {
        AutomationLevels.all.forEach { l ->
            SettingsChoiceRow(l.title, selected = shown.level == l.value, subtitle = l.about) { choose(l.value) }
        }
        val note = shown.error ?: if (busy && shown.level == null) "PC에서 지금 단계를 확인하는 중…" else null
        if (note != null) Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(
                note, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Gt.type.supporting,
                color = if (shown.error != null) MaterialTheme.colorScheme.error else Gt.colors.textSecondary,
            )
            if (shown.error != null) TextButton(onClick = { tick++ }, enabled = !busy) { Text("다시 확인") }
        }
    }
}
