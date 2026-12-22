package io.github.stopthinkingman.kirok.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.network.bridge.BridgeHealth
import io.github.stopthinkingman.kirok.network.bridge.ProviderStatus
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun providerLine(p: ProviderStatus): String = when {
    !p.installed -> "설치되지 않음"
    !p.enabled -> "꺼짐"
    p.loggedIn == false -> "로그인 필요"
    p.loggedIn == true -> "로그인됨"
    else -> "설치됨 · 로그인 확인 안 됨"
}

/** Settings > PC 브리지: subscription CLI status, their order and active automatic-save destinations. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PcSubscriptionStatus(s: AppSettings) {
    val context = LocalContext.current
    val g = context.graph
    val repo = g.settings
    var health by remember { mutableStateOf<BridgeHealth?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    var order by remember { mutableStateOf<List<String>>(emptyList()) }
    var saving by remember { mutableStateOf(false) }
    var orderError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun move(name: String, up: Boolean) {
        val before = order
        val wanted = PcStatusRules.moved(before, name, up) ?: return
        if (saving) return
        saving = true
        orderError = null
        order = wanted
        scope.launch {
            try {
                val r = PcStatusRules.saveOrder(before, wanted) { g.bridgeProbe(s.bridgeUrl, s.bridgeToken, g::bridgeSendAllowed).setProviderOrder(it) }
                order = r.order
                orderError = r.error
            } finally {
                saving = false
            }
        }
    }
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
            order = h.fallbackOrder.distinct()
            orderError = null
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
            TextButton(onClick = { tick++ }, enabled = !loading && !saving) { Text(if (loading) "확인 중…" else "다시 확인") }
        }
        val providers = PcStatusRules.sorted(health?.providers.orEmpty(), order)
        val canReorder = PcStatusRules.canReorder(health?.capabilities?.providerOrder == true, order)
        if (providers.isEmpty()) {
            Text(error ?: if (loading) "확인 중…" else "CLI 상태를 확인하지 못했어요", style = Gt.type.supporting)
        } else {
            providers.forEach { p ->
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        // The status goes below the name when the arrows leave too little room beside it.
                        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(GtSpace.sm, Alignment.Start)) {
                            Text(p.name, style = Gt.type.body)
                            Text(providerLine(p), style = Gt.type.supporting)
                        }
                        if (canReorder && p.name in order) for (up in listOf(true, false)) {
                            val possible = !saving && !loading && PcStatusRules.moved(order, p.name, up) != null
                            IconButton(
                                { move(p.name, up) }, enabled = possible,
                                modifier = Modifier.size(GtSpace.touch).semantics { contentDescription = "${p.name} 순서 ${if (up) "위로" else "아래로"}" },
                            ) { Text(if (up) "▲" else "▼", Modifier.clearAndSetSemantics { }) }
                        }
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
        orderError?.let { Text(it, style = Gt.type.supporting, color = MaterialTheme.colorScheme.error) }
        val caps = health?.capabilities ?: s.bridgeCapabilities
        val sinks = caps.sinks
        Text(
            if (caps.transcribe) "PC 로컬 전사 켜짐 · ${EngineCards.localModelLabel(caps.transcribeEngine)}"
            else "PC 로컬 전사 꺼짐 · PC 설정에서 Cohere Transcribe 2.0 Nano를 켤 수 있어요",
            style = Gt.type.body,
        )
        Text(PcStatusRules.sinksLine(sinks), style = Gt.type.body)
        PcStatusRules.sinksNote(sinks)?.let { Text(it, style = Gt.type.supporting) }
        Text(PcStatusRules.footer(canReorder), style = Gt.type.supporting)
    }
}
