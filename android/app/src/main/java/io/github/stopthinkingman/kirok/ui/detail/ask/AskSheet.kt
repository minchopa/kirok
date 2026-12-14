@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.detail.ask

import androidx.compose.runtime.saveable.rememberSaveable
import io.github.stopthinkingman.kirok.ui.ask.AskProviderChips
import io.github.stopthinkingman.kirok.ui.ask.AskProvider
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.model.Timestamps
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.AskRequest
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.ui.detail.*
import io.github.stopthinkingman.kirok.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@Composable
fun AskSheet(vm: DetailViewModel, s: AppSettings, seed: String, close: () -> Unit) {
    val graph = LocalContext.current.graph
    val messages by vm.askMessages.collectAsState()
    val state by vm.askState.collectAsState()
    var provider by rememberSaveable { mutableStateOf(AskProvider.AUTO) }
    var input by remember { mutableStateOf(seed.take(AskRequest.MAX_QUESTION)) }
    var status by remember { mutableStateOf("PC 연결 확인 중…") }
    var probe by remember { mutableIntStateOf(0) }
    val list = rememberLazyListState()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val scope = rememberCoroutineScope()
    val ready = status.isEmpty() && state !is AskState.Waiting
    LaunchedEffect(probe, s.bridgeUrl, s.bridgeToken) {
        status = "PC 연결 확인 중…"
        status = try {
            val caps = graph.bridgeProbe(s.bridgeUrl, s.bridgeToken).health().capabilities
            graph.settings.setBridgeCapabilities(s, caps)
            if (caps.ask) "" else "PC 브리지를 v0.2 이상으로 업데이트하고 질문 기능을 켜 주세요."
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { "PC 연결을 확인해 주세요. PC 전원과 브리지 설정을 확인하세요." }
    }
    LaunchedEffect(sheet) {
        snapshotFlow { sheet.isVisible }.first { it }
        sheet.expand()
    }
    DisposableEffect(vm) { onDispose { vm.cancelAsk() } }
    // v3.1 (red-team P1): blocked for Wi-Fi only after the send was accepted → the question comes back into the field.
    LaunchedEffect(state) {
        val st = state
        if (st is AskState.Failed && st.message == io.github.stopthinkingman.kirok.data.budget.WifiWait.ASK_BLOCKED && input.isBlank()) input = st.question
    }
    LaunchedEffect(messages.size, state) {
        if (messages.isNotEmpty() || state !is AskState.Idle) list.scrollToItem(if (state is AskState.Idle) messages.lastIndex else messages.size)
    }
    GtBottomSheet(close, "AI에게 질문", sheetState = sheet, scrollable = false,
        headerTrailing = { TextButton({ vm.clearAsk() }, enabled = state !is AskState.Waiting) { Text("대화 지우기") } },
        actions = {
            if (status.isNotEmpty()) TextButton({ probe++ }) { Text("$status  다시 확인") }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AskLogic.suggestions(vm.effectiveType()).forEach { q ->
                    AssistChip({ input = q }, { Text(q) })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(input, { input = it.take(AskRequest.MAX_QUESTION) }, Modifier.weight(1f), enabled = ready, maxLines = 3, placeholder = { Text("녹음에 대해 물어보세요") })
                GtIconButton(GtIcons.send, "보내기", { if (vm.ask(input, provider)) input = "" }, enabled = ready && input.isNotBlank())
            }
        }) {
        AskProviderChips(provider) { provider = it }
        LazyColumn(Modifier.fillMaxHeight(.9f), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(messages, key = { it.id }) { m ->
                val user = m.role == "user"
                val extras = remember(m) { vm.parseCitations(m) }
                Box(Modifier.fillMaxWidth(), contentAlignment = if (user) Alignment.CenterEnd else Alignment.CenterStart) {
                    Surface(shape = MaterialTheme.shapes.large, color = if (user) Gt.colors.accentMuted else Gt.colors.bgCard) {
                        Column(Modifier.padding(12.dp)) {
                            Text(m.text)
                            extras.citations.forEach { c ->
                                val ms = Timestamps.parseMs(c.t)
                                AssistChip({
                                    ms?.let(vm::jumpTo)
                                    scope.launch { if (sheet.hasPartiallyExpandedState) sheet.partialExpand() else close() }
                                }, { Text("${c.t}  ${c.quote}") }, enabled = ms != null)
                            }
                            extras.followUps.forEach { q -> AssistChip({ vm.ask(q, provider) }, { Text(q) }, enabled = ready) }
                        }
                    }
                }
            }
            item {
                when (val st = state) {
                    is AskState.Waiting -> {
                        var slow by remember(st) { mutableStateOf(false) }
                        LaunchedEffect(st) { delay((st.startedAtMs + 30000 - System.currentTimeMillis()).coerceAtLeast(0)); slow = true }
                        Column {
                            Text(st.question)
                            GtSkeleton(Modifier.fillMaxWidth())
                            Text(if (slow) "조금 더 걸리고 있어요" else "PC에서 답을 만들고 있어요 · 보통 15~30초")
                            TextButton(vm::cancelAsk) { Text("취소") }
                        }
                    }
                    is AskState.Failed -> TextButton({ input = st.question; probe++ }) { Text("${st.message} · 질문 복원") }
                    else -> Unit
                }
            }
        }
    }
}
