@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package io.github.stopthinkingman.kirok.ui.detail

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.ui.components.*
import java.io.File
import java.util.UUID

/** `내 표시 N` (§6.3): time, note, photo; tap → play from there. */
@Composable
fun MomentsCard(moments: List<MomentEntity>, vm: DetailViewModel, onPhoto: (String) -> Unit) {
    var editing by remember { mutableStateOf<MomentEntity?>(null) }
    GtCard(Modifier.fillMaxWidth()) {
        Text("내 표시 ${moments.size}", style = MaterialTheme.typography.titleSmall)
        moments.forEach { m ->
            Row(Modifier.fillMaxWidth().clickable { vm.jumpTo(m.tMs) }.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("⚑ " + TranscriptFormatter.timestamp(m.tMs), style = MaterialTheme.typography.labelMedium)
                Column(Modifier.weight(1f)) {
                    m.text?.let { Text(it) }
                    m.photoText?.let { Text("사진 글자: " + it.take(80), style = MaterialTheme.typography.bodySmall, maxLines = 2) }
                    if (m.photoPath != null) TextButton({ onPhoto(m.photoPath) }) { Text("사진 보기") }
                }
                TextButton({ editing = m }) { Text("편집") }
            }
        }
    }
    editing?.let { m ->
        var text by remember(m) { mutableStateOf(m.text.orEmpty()) }
        GtBottomSheet({ editing = null }, "표시 · ${TranscriptFormatter.timestamp(m.tMs)}") {
            OutlinedTextField(text, { text = it.take(500) }, Modifier.fillMaxWidth(), label = { Text("메모") })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ vm.setMomentText(m.id, text); editing = null }) { Text("저장") }
                TextButton({ vm.deleteMoment(m.id); editing = null }) { Text("삭제") }
            }
        }
    }
}

/** ⚑ long press: note or photo at the current position. Camera app via ACTION_IMAGE_CAPTURE (no CAMERA permission). */
@Composable
fun MomentSheet(tMs: Long, vm: DetailViewModel, close: () -> Unit) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    var shot by remember { mutableStateOf<Uri?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = shot
        if (ok && uri != null) vm.attachPhoto(tMs, uri, deleteSource = true)
        else uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        close()
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.attachPhoto(tMs, uri, deleteSource = false)
        close()
    }
    GtBottomSheet(close, "표시 · ${TranscriptFormatter.timestamp(tMs)}") {
        OutlinedTextField(text, { text = it.take(500) }, Modifier.fillMaxWidth(), label = { Text("메모(선택)") })
        Button({ vm.addMoment(tMs, text); close() }, Modifier.fillMaxWidth()) { Text("표시 저장") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({
                val dir = File(context.cacheDir, "captures").apply { mkdirs() }
                val f = File(dir, UUID.randomUUID().toString() + ".jpg")
                val uri = FileProvider.getUriForFile(context, context.packageName + ".files", f)
                shot = uri
                runCatching { camera.launch(uri) }.onFailure { f.delete(); close() }
            }) { Text("사진 찍기") }
            OutlinedButton({ gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text("앨범에서") }
        }
        Text("사진은 위치 정보(EXIF)를 지우고 앱 안에만 저장합니다. 글자 인식은 기기에서만 합니다.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun PhotoViewer(file: File, close: () -> Unit) {
    val bmp = remember(file) { runCatching { BitmapFactory.decodeFile(file.path)?.asImageBitmap() }.getOrNull() }
    Dialog(close) {
        Surface {
            if (bmp != null) Image(bmp, null, Modifier.fillMaxWidth().clickable(onClick = close))
            else Text("사진을 열 수 없습니다", Modifier.padding(24.dp))
        }
    }
}

/** 찾아 바꾸기 (§6.4): preview the count, then one overlay edit per changed utterance. */
@Composable
fun FindReplaceSheet(eff: List<EffectiveUtterance>, vm: DetailViewModel, close: () -> Unit) {
    var find by remember { mutableStateOf("") }
    var replace by remember { mutableStateOf("") }
    val hits = remember(eff, find, replace) { EffectiveTranscript.replaceAll(eff, find, replace) }
    val count = remember(eff, find) { EffectiveTranscript.count(eff, find) }
    val glossary by vm.glossary.collectAsState()
    // §6.6: glossary mis-hearings found in this transcript are offered, never applied automatically.
    val suggestions = remember(eff, glossary) { io.github.stopthinkingman.kirok.data.glossary.GlossaryRules.suggestions(glossary, eff.map { it.text }) }
    GtBottomSheet(close, "찾아 바꾸기") {
        if (suggestions.isNotEmpty()) {
            Text("용어집 추천", style = MaterialTheme.typography.labelMedium)
            suggestions.take(5).forEach { s ->
                TextButton({ find = s.misheard; replace = s.term }) { Text("${s.count}곳의 '${s.misheard}'을(를) '${s.term}'(으)로 바꿀까요?") }
            }
        }
        OutlinedTextField(find, { find = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("찾을 말") })
        OutlinedTextField(replace, { replace = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("바꿀 말") })
        Text("${count}건 일치 · 발화 ${hits.size}개 수정", style = MaterialTheme.typography.bodySmall)
        hits.take(5).forEach { (u, next) -> Text("${TranscriptFormatter.timestamp(u.startMs)}  $next", style = MaterialTheme.typography.bodySmall, maxLines = 2) }
        Button({ vm.replaceAll(find, replace); close() }, enabled = hits.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("모두 바꾸기") }
    }
}

/** 화자 관리 (§6.4): all names at once; "합치기" = giving two speakers the same name. v0.4.1 voice registration + candidates. */
@Composable
fun SpeakerSheet(eff: List<EffectiveUtterance>, aliases: Map<String, String>, defaults: Map<String, String>, ai: Set<String>, counterpart: String?, vm: DetailViewModel, close: () -> Unit) {
    val speakers = remember(eff) { EffectiveTranscript.speakers(eff) }
    val stats = remember(eff) { eff.groupBy { it.speaker }.mapValues { (_, us) -> us.size to us.sumOf { it.endMs - it.startMs } } }
    val initial = remember { aliases }
    val merged = remember { mutableSetOf<String>() }
    val handled = remember { mutableSetOf<String>() }
    val names = remember { mutableStateMapOf<String, String>().apply { speakers.forEach { put(it, aliases[it].orEmpty()) } } }
    val rememberVoice = remember { mutableStateMapOf<String, Boolean>() }
    val speakerVoices by vm.speakerVoices.collectAsState()
    val profiles by vm.voiceProfiles.collectAsState()
    val profilesById = remember(profiles) { profiles.associateBy { it.id } }
    val voiceFor = remember(speakerVoices) { speakerVoices.associateBy { it.speaker } }
    fun usable(sp: String): Boolean {
        val sv = voiceFor[sp] ?: return false
        return sv.decision != io.github.stopthinkingman.kirok.voice.VoiceMatcher.DECISION_UNRELIABLE
    }
    var presets by remember { mutableStateOf(listOfNotNull("나", counterpart)) }
    LaunchedEffect(Unit) { presets = (presets + vm.aliasPresets()).distinct().take(12) }
    var focus by remember { mutableStateOf(speakers.firstOrNull()) }
    GtBottomSheet(close, "화자 관리") {
        speakers.forEach { sp ->
            val (n, ms) = stats[sp] ?: (0 to 0L)
            Text("${SpeakerLabels.display(sp, defaults)} · 발화 ${n}개 · ${TranscriptFormatter.timestamp(ms)}", style = MaterialTheme.typography.labelMedium)
            if (sp in ai && names[sp] == aliases[sp]) Text("AI 추정")
            val sv = voiceFor[sp]
            val candidate = if (sv?.decision == io.github.stopthinkingman.kirok.voice.VoiceMatcher.DECISION_CANDIDATE) {
                sv.matchedProfileId?.let { profilesById[it] }
            } else null
            if (candidate != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    AssistChip({ vm.acceptVoiceCandidate(sp, candidate.id); names[sp] = candidate.name; handled += sp }, { Text("${candidate.name}일 수 있어요") })
                    TextButton({ vm.rejectVoiceCandidate(sp) }) { Text("아니에요") }
                }
            }
            OutlinedTextField(
                names[sp].orEmpty(), { names[sp] = it.take(30) }, Modifier.fillMaxWidth().let { m -> m },
                singleLine = true, placeholder = { Text(SpeakerLabels.display(sp, defaults)) },
                trailingIcon = { TextButton({ focus = sp }) { Text(if (focus == sp) "✓" else "선택") } },
            )
            if (usable(sp)) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(rememberVoice[sp] ?: true, { rememberVoice[sp] = it })
                Text("이 목소리 기억하기", Modifier.weight(1f))
                TextButton({ vm.registerSelfVoice(sp); names[sp] = "나"; handled += sp }) { Text("내 목소리로 등록") }
            }
            val others = speakers.filter { it != sp }
            if (others.isNotEmpty() && (stats[sp]?.first ?: 0) <= 5) Row(Modifier.horizontalScroll(rememberScrollState())) {
                others.forEach { o ->
                    TextButton({ merged.addAll(listOf(sp, o)); names[sp] = names[o].orEmpty().ifBlank { SpeakerLabels.display(o, defaults) }; if (names[o].isNullOrBlank()) names[o] = SpeakerLabels.display(o, defaults) }) {
                        val mergeLabel = (names[o]?.takeIf { it.isNotBlank() } ?: defaults[o]).orEmpty()
                        Text("$mergeLabel${waGwa(mergeLabel)} 합치기")
                    }
                }
            }
        }
        Text("자주 쓰는 이름", style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            presets.forEach { p -> AssistChip({ focus?.let { names[it] = p } }, { Text(p) }) }
        }
        Text("음성 지문은 이 기기에만 저장되며, 이름을 저장할 때 켜 둔 화자의 목소리를 기억합니다.", style = MaterialTheme.typography.bodySmall)
        Button({
            val changed = names.filter { (id, value) ->
                id !in handled && (id in merged || initial[id].orEmpty() != value.trim())
            }
            val remember = changed.keys.filter { usable(it) && (rememberVoice[it] ?: true) }.toSet()
            vm.saveAliases(changed, remember)
            close()
        }, Modifier.fillMaxWidth()) { Text("저장") }
    }
}

/**
 * 정리본 (§6.4): read-only polished text. With a v0.3 bridge the PC polishes in batches (stored, resumable); otherwise
 * the on-device "빠른 정리" removes fillers and repeats (display only). Search, Ask, summaries and SRT keep the original.
 */
@Composable
fun PolishedView(
    eff: List<EffectiveUtterance>, aliases: Map<String, String>, vm: DetailViewModel, onSeek: (Long) -> Unit, back: () -> Unit,
) {
    val settings by vm.settings.collectAsState()
    val polished by vm.polished.collectAsState()
    val progress by vm.polishProgress.collectAsState()
    val bridge = settings?.let { it.bridgeConfigured && it.bridgeCapabilities.polish } == true
    var quick by remember { mutableStateOf(!bridge) }
    val lines = remember(eff, polished, quick) {
        if (quick) eff.map { io.github.stopthinkingman.kirok.data.polish.PolishedLine(it, io.github.stopthinkingman.kirok.data.polish.QuickPolish.clean(it.text), true) }
        else io.github.stopthinkingman.kirok.data.polish.PolishRules.display(eff, polished)
    }
    val coverage = remember(eff, polished) { io.github.stopthinkingman.kirok.data.polish.PolishRules.coverage(eff, polished) }
    androidx.compose.foundation.lazy.LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(false, back, { Text("원문") })
                FilterChip(true, {}, { Text("정리본") })
            }
            if (bridge) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(!quick, { quick = false }, { Text("PC 정리 ${(coverage * 100).toInt()}%") })
                FilterChip(quick, { quick = true }, { Text("빠른 정리(기기)") })
            }
            val p = progress
            when {
                quick -> Text(
                    if (bridge) "기기에서 추임새·반복만 걷어낸 미리 보기입니다." else "PC 브리지(v0.3)가 없어 기기에서 추임새·반복만 걷어냅니다. 품질은 낮지만 오프라인에서 동작합니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
                p != null -> Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator({ if (p.totalBatches == 0) 0f else p.doneBatches / p.totalBatches.toFloat() }, Modifier.weight(1f))
                    Text("${p.doneBatches}/${p.totalBatches}", style = MaterialTheme.typography.labelSmall)
                    TextButton(vm::cancelPolish) { Text("멈추기") }
                }
                coverage < 1f -> {
                    Text("PC 구독 AI가 뜻은 그대로 두고 추임새·반복·말더듬만 정리합니다(비용 0원). 묶음마다 저장되어 중간에 끊겨도 이어서 합니다.", style = MaterialTheme.typography.bodySmall)
                    Button({ vm.startPolish(eff) }) { Text(if (coverage > 0f) "이어서 정리하기" else "정리본 만들기") }
                }
                else -> Text("정리본은 읽기용입니다. 검색·질문·요약은 원문(교정본)을 씁니다.", style = MaterialTheme.typography.bodySmall)
            }
        }
        items(lines.size) { i ->
            val l = lines[i]
            Column(Modifier.fillMaxWidth().clickable { onSeek(l.utterance.startMs) }) {
                Text(
                    (l.utterance.speaker?.let { SpeakerLabels.display(it, aliases) + "  " } ?: "") + TranscriptFormatter.timestamp(l.utterance.startMs) +
                        if (!l.polished) "  · 원문" else "",
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(l.text, style = MaterialTheme.typography.bodyLarge)
            }
        }
        item { Spacer(Modifier.height(80.dp)) }
    }
}


/** Korean pair particle 와/과 after the last character (Hangul final consonant, or Korean digit reading). */
internal fun waGwa(word: String): String {
    val last = word.trimEnd().lastOrNull() ?: return "와"
    val hasFinal = when (last) {
        in '가'..'힣' -> (last.code - 0xAC00) % 28 != 0
        '0', '1', '3', '6', '7', '8' -> true // 영 일 삼 육 칠 팔
        '2', '4', '5', '9' -> false // 이 사 오 구
        else -> false
    }
    return if (hasFinal) "과" else "와"
}
