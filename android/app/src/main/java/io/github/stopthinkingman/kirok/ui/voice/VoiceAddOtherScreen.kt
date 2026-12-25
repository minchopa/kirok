package io.github.stopthinkingman.kirok.ui.voice

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.settings.SettingsGroup
import io.github.stopthinkingman.kirok.ui.settings.SettingsPage
import io.github.stopthinkingman.kirok.ui.settings.SettingsRow
import io.github.stopthinkingman.kirok.ui.settings.VoiceEnrollSheet
import io.github.stopthinkingman.kirok.ui.settings.voiceLabel
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.grouped
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import io.github.stopthinkingman.kirok.voice.VoiceLearner
import io.github.stopthinkingman.kirok.voice.VoiceMessages
import io.github.stopthinkingman.kirok.voice.VoiceModels
import io.github.stopthinkingman.kirok.voice.VoiceStore
import io.github.stopthinkingman.kirok.voice.installing
import kotlinx.coroutines.launch

/**
 * 설정 > 화자 · 음성 지문 > 다른 사람 목소리: recent unregistered speakers first (listen briefly, type a name, one tap),
 * then a 5-second direct recording. Same learning path as renaming a speaker in a recording.
 */
@Composable
fun VoiceAddOtherScreen(settings: AppSettings, onBack: () -> Unit) {
    val context = LocalContext.current
    val g = context.graph
    val scope = rememberCoroutineScope()
    val messages = remember { SnackbarHostState() }
    fun say(text: String) { scope.launch { messages.showSnackbar(text) } }
    val spec = VoiceModels.byId(settings.voiceModelId) ?: VoiceModels.default
    val model by remember(spec.id) { g.voiceModels.observe(spec) }.collectAsState(initial = null)
    LaunchedEffect(spec.id) { g.voiceModels.prepare(spec) }
    val ready = model == ModelState.Ready || g.voiceModels.isReady(spec)
    val usable = settings.voiceIdEnabled && ready
    val profiles by g.voiceStore.observeProfiles().collectAsState(initial = emptyList())
    val selfNames = remember(profiles) { profiles.filter { it.isSelf }.map { it.name }.toSet() + VoiceLearner.SELF_NAME }

    var rows by remember { mutableStateOf<List<VoiceLearnRules.Unregistered>?>(null) }
    var refresh by remember { mutableStateOf(0) }
    LaunchedEffect(refresh, usable) { rows = if (usable) g.voiceLearner.unregisteredSpeakers() else emptyList() }
    // By recording and speaker, and kept when the activity is made anew (rotation, theme, font).
    var names by rememberSaveable { mutableStateOf(emptyMap<String, String>()) }
    var field by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var direct by rememberSaveable { mutableStateOf(false) }
    var consent by rememberSaveable { mutableStateOf(false) }

    val preview = rememberClipPreview()

    SettingsPage("다른 사람 목소리", onBack, messages = messages) {
        if (!settings.voiceIdEnabled) {
            SettingsGroup(footer = "음성 지문을 켜면 다른 사람 목소리를 등록할 수 있어요.") {
                SettingsRow("음성 지문이 꺼져 있어요", value = "켜기", chevron = true, onClick = { consent = true })
            }
            if (consent) VoiceConsentSheet { consent = false }
            return@SettingsPage
        }
        if (!ready) {
            val waiting = model.installing()
            SettingsGroup(footer = "음성 모델을 받으면 등록할 수 있어요.") {
                SettingsRow(model.voiceLabel(), value = if (waiting) null else "받기", chevron = !waiting, enabled = !waiting, onClick = { g.voiceModels.install(spec) })
            }
            return@SettingsPage
        }
        SettingsGroup(header = "최근 녹음에서", footer = "들어 보고 이름을 넣으면 바로 기억합니다.") {
            val list = rows
            when {
                list == null -> SettingsRow("찾는 중…", enabled = false)
                list.isEmpty() -> SettingsRow("등록할 화자가 없어요", enabled = false)
                else -> list.forEach { row ->
                    val key = "${row.recordingId}/${row.speaker}"
                    val name = names[key] ?: row.suggestion.orEmpty()
                    key(key) { UnregisteredRow(
                        row = row,
                        name = name,
                        playing = preview.playing == key,
                        busy = busy == key,
                        onName = { names = names + (key to it.take(VoiceStore.MAX_NAME)) },
                        onPreview = {
                            scope.launch {
                                val rec = g.recordings.get(row.recordingId) ?: return@launch
                                preview.toggle(key, rec.mediaUri, row.previewStartMs, row.previewEndMs)
                            }
                        },
                        onRegister = register@{
                            VoiceLearnRules.nameProblem(name, selfNames)?.let { say(it); return@register }
                            busy = key
                            if (preview.playing == key) preview.stop()
                            scope.launch {
                                val rec = g.recordings.get(row.recordingId)
                                if (rec == null || !VoiceLearnRules.same(row, g.voiceLearner.utterancesOf(rec.id, rec))) {
                                    busy = null
                                    VoiceMessages.forPlan(VoiceLearnRules.Plan.SKIP_GONE)?.let { say(it.text) }
                                    names = names - key
                                    refresh++
                                    return@launch
                                }
                                val outcome = g.voiceLearner.nameAndLearn(row.recordingId, row.speaker, name, announce = false)
                                busy = null
                                VoiceMessages.forOutcome(outcome)?.let { say(it.text) }
                                names = names - key
                                refresh++
                            }
                        },
                        cursor = field == key,
                        onCursor = { on -> field = if (on) key else field.takeIf { it != key } },
                    ) }
                }
            }
        }
        SettingsGroup(header = "직접 녹음") {
            SettingsRow("${VoiceLearnRules.MIN_SPEECH_MS / 1000}초 녹음으로 등록", chevron = true, onClick = { direct = true })
        }
    }

    if (direct) VoiceEnrollSheet(
        spec = spec,
        onDismiss = { direct = false },
        onDone = { say(it) },
        isSelf = false,
        selfNames = selfNames,
    )
}

/** One line: ▶ · "화자 2 · 회의 제목" · name field · 등록. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnregisteredRow(
    row: VoiceLearnRules.Unregistered,
    name: String,
    playing: Boolean,
    busy: Boolean,
    onName: (String) -> Unit,
    onPreview: () -> Unit,
    onRegister: () -> Unit,
    /** The cursor was here before the screen was made anew. */
    cursor: Boolean,
    onCursor: (Boolean) -> Unit,
) {
    val c = Gt.colors
    val edit = io.github.stopthinkingman.kirok.ui.common.rememberNameEdit(name)
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val g = c.grouped
    BoxWithConstraints {
    // In a narrow window or with a large font the name goes under the title, over the whole width.
    val tight = maxWidth / LocalDensity.current.fontScale < 280.dp
    LaunchedEffect(tight) { if (cursor) { withFrameNanos { }; runCatching { focus.requestFocus() } } }
    FlowRow(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 8.dp, end = 12.dp),
        verticalArrangement = Arrangement.Center, maxItemsInEachRow = if (tight) 2 else Int.MAX_VALUE,
    ) {
        ClipButton(playing, if (playing) "듣기 멈춤" else "짧게 들어보기", onPreview)
        Text(
            "${row.label} · ${row.title}", Modifier.weight(1f).align(Alignment.CenterVertically).padding(start = 4.dp, end = 8.dp),
            style = TextStyle(fontSize = 17.sp, lineHeight = 22.sp), color = c.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        BasicTextField(
            value = edit.value(name),
            onValueChange = { t -> edit.typed(t, VoiceStore.MAX_NAME).let { if (it != name) onName(it) } },
            modifier = (if (tight) Modifier.weight(1f).padding(start = 12.dp) else Modifier.width(96.dp)).align(Alignment.CenterVertically).focusRequester(focus).onFocusChanged {
                if (it.isFocused != focused) onCursor(it.isFocused)
                focused = it.isFocused
            }.semantics { contentDescription = "${row.label} 이름" },
            singleLine = true,
            textStyle = TextStyle(fontSize = 17.sp, color = c.textPrimary, textAlign = TextAlign.End),
            cursorBrush = SolidColor(g.link),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) onRegister() }),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterEnd) {
                    if (name.isEmpty()) Text("이름", style = TextStyle(fontSize = 17.sp, textAlign = TextAlign.End), color = g.header)
                    inner()
                }
            },
        )
        Text(
            if (busy) "…" else "등록",
            Modifier.align(Alignment.CenterVertically).padding(start = 12.dp).clip(GtShapes.full).clickable(enabled = name.isNotBlank() && !busy, role = Role.Button, onClick = onRegister)
                .padding(horizontal = 4.dp, vertical = 10.dp),
            style = TextStyle(fontSize = 17.sp, lineHeight = 22.sp),
            color = if (name.isNotBlank()) g.link else c.textDisabled,
        )
    }
    }
}
