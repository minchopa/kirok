package io.github.stopthinkingman.kirok.ui.voice

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.GtIcon
import io.github.stopthinkingman.kirok.ui.settings.SettingsGroup
import io.github.stopthinkingman.kirok.ui.settings.SettingsPage
import io.github.stopthinkingman.kirok.ui.settings.SettingsRow
import io.github.stopthinkingman.kirok.ui.settings.VoiceEnrollSheet
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.grouped
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import io.github.stopthinkingman.kirok.voice.VoiceLearner
import io.github.stopthinkingman.kirok.voice.VoiceModels
import io.github.stopthinkingman.kirok.voice.VoiceStore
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
    val usable = settings.voiceIdEnabled && g.voiceModels.isReady(spec)
    val profiles by g.voiceStore.observeProfiles().collectAsState(initial = emptyList())
    val selfNames = remember(profiles) { profiles.filter { it.isSelf }.map { it.name }.toSet() + VoiceLearner.SELF_NAME }

    var rows by remember { mutableStateOf<List<VoiceLearnRules.Unregistered>?>(null) }
    var refresh by remember { mutableStateOf(0) }
    LaunchedEffect(refresh, usable) { rows = if (usable) g.voiceLearner.unregisteredSpeakers() else emptyList() }
    val names = remember { mutableStateMapOf<String, String>() }
    var busy by remember { mutableStateOf<String?>(null) }
    var direct by remember { mutableStateOf(false) }

    // Throwaway preview player (not the app's media session): takes audio focus, so other playback pauses.
    val preview = remember {
        ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
        }
    }
    var previewKey by remember { mutableStateOf<String?>(null) }
    DisposableEffect(preview) {
        val l = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) previewKey = null }
        }
        preview.addListener(l)
        onDispose { preview.removeListener(l); preview.release() }
    }
    fun togglePreview(key: String, row: VoiceLearnRules.Unregistered, uri: String) {
        if (previewKey == key) { preview.stop(); previewKey = null; return }
        preview.setMediaItem(
            MediaItem.Builder().setUri(Uri.parse(uri)).setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder().setStartPositionMs(row.previewStartMs).setEndPositionMs(row.previewEndMs).build(),
            ).build(),
        )
        preview.prepare()
        preview.play()
        previewKey = key
    }

    SettingsPage("다른 사람 목소리", onBack, backLabel = "뒤로", messages = messages) {
        if (!usable) {
            SettingsGroup(footer = "설정 > 화자 · 음성 지문에서 ‘이름 자동 표시’를 켜면 등록할 수 있어요.") {
                SettingsRow("음성 지문이 꺼져 있어요", enabled = false)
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
                    UnregisteredRow(
                        row = row,
                        name = name,
                        playing = previewKey == key,
                        busy = busy == key,
                        onName = { names[key] = it.take(VoiceStore.MAX_NAME) },
                        onPreview = {
                            scope.launch {
                                val rec = g.recordings.get(row.recordingId) ?: return@launch
                                togglePreview(key, row, rec.mediaUri)
                            }
                        },
                        onRegister = register@{
                            VoiceLearnRules.nameProblem(name, selfNames)?.let { say(it); return@register }
                            busy = key
                            if (previewKey == key) { preview.stop(); previewKey = null }
                            scope.launch {
                                val outcome = g.voiceLearner.nameAndLearn(row.recordingId, row.speaker, name, announce = false)
                                busy = null
                                say(if (outcome.learned) "${outcome.name} 목소리를 기억했어요" else "이 화자는 말소리가 부족해 등록하지 못했어요")
                                names.remove(key)
                                refresh++
                            }
                        },
                    )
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
@Composable
private fun UnregisteredRow(
    row: VoiceLearnRules.Unregistered,
    name: String,
    playing: Boolean,
    busy: Boolean,
    onName: (String) -> Unit,
    onPreview: () -> Unit,
    onRegister: () -> Unit,
) {
    val c = Gt.colors
    val g = c.grouped
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 8.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(44.dp).clip(GtShapes.full).clickable(role = Role.Button, onClick = onPreview)
                .semantics { contentDescription = if (playing) "듣기 멈춤" else "짧게 들어보기" },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(30.dp).clip(GtShapes.full).background(g.link.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                GtIcon(if (playing) GtIcons.pause else GtIcons.play, null, tint = g.link, size = 18.dp)
            }
        }
        Text(
            "${row.label} · ${row.title}", Modifier.weight(1f).padding(start = 4.dp, end = 8.dp),
            style = TextStyle(fontSize = 17.sp, lineHeight = 22.sp), color = c.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        BasicTextField(
            value = name,
            onValueChange = onName,
            modifier = Modifier.width(96.dp).semantics { contentDescription = "${row.label} 이름" },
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
        Spacer(Modifier.width(12.dp))
        Text(
            if (busy) "…" else "등록",
            Modifier.clip(GtShapes.full).clickable(enabled = name.isNotBlank() && !busy, role = Role.Button, onClick = onRegister)
                .padding(horizontal = 4.dp, vertical = 10.dp),
            style = TextStyle(fontSize = 17.sp, lineHeight = 22.sp),
            color = if (name.isNotBlank()) g.link else c.textDisabled,
        )
    }
}
