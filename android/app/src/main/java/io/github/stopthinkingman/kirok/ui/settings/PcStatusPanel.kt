package io.github.stopthinkingman.kirok.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.network.bridge.BridgeHealth
import io.github.stopthinkingman.kirok.network.bridge.ProviderStatus
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import kotlinx.coroutines.CancellationException

private fun sinkLabel(name: String): String = when (name.lowercase()) {
    "markdown" -> "Markdown"
    "hindsight" -> "Hindsight"
    "notion" -> "Notion"
    else -> name
}

private fun providerLine(p: ProviderStatus): String = when {
    !p.installed -> "설치되지 않음"
    !p.enabled -> "꺼짐"
    p.loggedIn == false -> "로그인 필요"
    p.loggedIn == true -> "로그인됨"
    else -> "설치됨 · 로그인 확인 안 됨"
}

/** Settings > PC 브리지: subscription CLI status (read-only) and active automatic-save destinations. */
@Composable
internal fun PcSubscriptionStatus(s: AppSettings) {
    val context = LocalContext.current
    val g = context.graph
    val repo = g.settings
    var health by remember { mutableStateOf<BridgeHealth?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(s.bridgeUrl, s.bridgeToken, tick) {
        if (!s.bridgeConfigured) {
            health = null
            error = null
            loading = false
            return@LaunchedEffect
        }
        loading = true
        error = null
        try {
            val h = g.bridgeProbe(s.bridgeUrl, s.bridgeToken).health()
            health = h
            if (h.capabilities != s.bridgeCapabilities) repo.setBridgeCapabilities(s, h.capabilities)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            health = null
            error = "PC 상태를 확인할 수 없어요. PC와 Tailscale 연결을 확인해 주세요."
        } finally {
            loading = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
        if (!s.bridgeConfigured) {
            Text("PC 브리지를 연결하면 구독 CLI 상태와 자동 저장 대상을 확인할 수 있어요.", style = Gt.type.supporting)
            return@Column
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("구독 CLI 상태", style = Gt.type.label, modifier = Modifier.weight(1f))
            TextButton(onClick = { tick++ }, enabled = !loading) { Text(if (loading) "확인 중…" else "다시 확인") }
        }
        val providers = health?.providers.orEmpty()
        if (providers.isEmpty()) {
            Text(error ?: if (loading) "확인 중…" else "CLI 상태를 확인하지 못했어요", style = Gt.type.supporting)
        } else {
            providers.forEach { p ->
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(p.name, style = Gt.type.body, modifier = Modifier.weight(1f))
                        Text(providerLine(p), style = Gt.type.supporting)
                    }
                    val facts = listOfNotNull(
                        p.version,
                        p.lastOkAt?.takeIf { it.isNotBlank() }?.let { "최근 성공 $it" },
                    ).joinToString(" · ")
                    if (facts.isNotBlank()) Text(facts, style = Gt.type.supporting)
                    p.lastError?.takeIf { it.isNotBlank() }?.let {
                        Text("최근 오류: $it", style = Gt.type.supporting, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        val caps = health?.capabilities ?: s.bridgeCapabilities
        val sinks = caps.sinks
        Text(
            if (caps.transcribe) "PC 로컬 전사 켜짐 · ${EngineCards.localModelLabel(caps.transcribeEngine)}"
            else "PC 로컬 전사 꺼짐 · PC 설정에서 Cohere Transcribe 2.0 Nano를 켤 수 있어요",
            style = Gt.type.body,
        )
        Text(
            if (sinks.isEmpty()) "PC 자동 저장이 꺼져 있어요 · PC 설정에서 켜면 여기에 표시됩니다"
            else "PC가 요약을 ${sinks.joinToString(", ") { sinkLabel(it) }}에 자동 저장 중",
            style = Gt.type.body,
        )
        Text(
            "Hindsight로 저장한 내용은 사실 추출 과정에서 Hindsight에 설정된 외부 AI 서비스로 전송될 수 있습니다.",
            style = Gt.type.supporting,
        )
        Text(
            "PC에 설치된 공식 CLI를 그대로 실행하며 로그인 정보에 접근하지 않습니다. 각 서비스 약관과 사용량 한도는 사용자 계정에 적용됩니다. CLI 순서와 사용 여부는 PC 설정 파일에서만 바꿀 수 있어요.",
            style = Gt.type.supporting,
        )
    }
}
