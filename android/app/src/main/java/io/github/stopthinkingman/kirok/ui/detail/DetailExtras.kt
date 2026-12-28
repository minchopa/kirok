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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.voice.VoiceStatus
import io.github.stopthinkingman.kirok.ui.common.rememberNameEdit
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** `내 표시 N` (§6.3): first three rows only; `모두 보기` opens the shared [MomentsSheet]. */
@Composable
fun MomentsCard(
    moments: List<MomentEntity>,
    utterances: List<EffectiveUtterance>,
    hasTimedTranscript: Boolean,
    vm: DetailViewModel,
    onPhoto: (String) -> Unit,
    onOpenAll: () -> Unit,
    onEdit: (MomentEntity) -> Unit,
) {
    val starts = remember(utterances, hasTimedTranscript) { if (hasTimedTranscript) utterances.map { it.startMs } else emptyList() }
    val shown = moments.take(3)
    val utterancesByMoment = remember(shown, starts, utterances) {
        if (starts.isEmpty()) emptyMap() else shown.associate { m ->
            m.id to (io.github.stopthinkingman.kirok.data.moments.MomentRules.utteranceIndexAt(starts, m.tMs)?.let { utterances.getOrNull(it)?.text }.orEmpty())
        }
    }
    GtCard(Modifier.fillMaxWidth()) {
        Text("내 표시 ${moments.size}", style = MaterialTheme.typography.titleSmall)
        shown.forEach { m ->
            val utterance = utterancesByMoment[m.id]
            MomentRow(
                m, utterance, highlighted = false, onClick = { vm.jumpTo(m.tMs) },
                onPhoto = onPhoto, onEdit = { onEdit(m) },
            )
        }
        if (moments.size > 3) TextButton({ onOpenAll() }, Modifier.fillMaxWidth()) { Text("모두 보기 (${moments.size})") }
    }
}

/** ⚑ long press: note or photo at the current position. Camera app via ACTION_IMAGE_CAPTURE (no CAMERA permission). */
@Composable
fun MomentSheet(tMs: Long, vm: DetailViewModel, close: () -> Unit) {
    val context = LocalContext.current
    // Saved: the activity may be recreated while the camera app is open.
    var text by rememberSaveable { mutableStateOf("") }
    var shot by rememberSaveable { mutableStateOf<Uri?>(null) }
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

/**
 * 화자 관리 (§6.4): all names at once; "합치기" = giving two speakers the same name. v0.4.1 voice registration + candidates.
 * [only]: opened from this speaker's chip, shows this one alone; [onAll] shows the others too and keeps what is typed.
 * What is typed, and where the cursor is, belongs to a speaker and outlives a new activity ([SpeakerDraft]).
 */
@Composable
fun SpeakerSheet(transcriptKey: String, eff: List<EffectiveUtterance>, aliases: Map<String, String>, defaults: Map<String, String>, ai: Set<String>, counterpart: String?, vm: DetailViewModel, close: () -> Unit, only: String? = null, onAll: () -> Unit = {}, play: SpeakerPlay? = null) {
    val speakers = remember(eff) { EffectiveTranscript.speakers(eff) }
    // Separated again meanwhile, that speaker may be gone: then all of them.
    val single = only != null && only in speakers
    val seen = if (single) listOf(only!!) else speakers
    val stats = remember(eff) { eff.groupBy { it.speaker }.mapValues { (_, us) -> us.size to us.sumOf { it.endMs - it.startMs } } }
    var held by rememberSaveable(stateSaver = SpeakerDraft.Saver) { mutableStateOf(SpeakerDraft(transcriptKey)) }
    val draft = held.kept(transcriptKey, speakers)
    fun change(by: SpeakerDraft.() -> SpeakerDraft) { held = held.kept(transcriptKey, speakers).by() }
    val speakerVoices by vm.speakerVoices.collectAsState()
    val profiles by vm.voiceProfiles.collectAsState()
    val autoLearned by vm.autoLearnedSpeakers.collectAsState()
    val found by vm.foundByVoice.collectAsState()
    val facts by vm.voiceFacts.collectAsState()
    val registered = remember(profiles) { profiles.map { it.name }.toSet() }
    val again = remember(facts, registered) { VoiceStatus.again(facts, registered) }
    val autos = seen.mapNotNull { sp -> draft.auto(sp, aliases, ai, autoLearned, found)?.let { sp to it } }.toMap()
    val profilesById = remember(profiles) { profiles.associateBy { it.id } }
    val voiceFor = remember(speakerVoices) { speakerVoices.associateBy { it.speaker } }
    val candidates = remember(voiceFor, profilesById) {
        voiceFor.filterValues { it.decision == io.github.stopthinkingman.kirok.voice.VoiceMatcher.DECISION_CANDIDATE && it.matchedProfileId in profilesById }.keys
    }
    var presets by remember { mutableStateOf(listOfNotNull("나", counterpart)) }
    LaunchedEffect(Unit) { presets = (presets + vm.aliasPresets()).distinct().take(12) }
    val target = if (single) only else draft.target ?: speakers.firstOrNull()
    val voiceOn = LocalContext.current.graph.settings.settings.collectAsState(null).value?.voiceIdEnabled
    // Asked for while fingerprints are off: first the consent, then this speaker. A message would be hidden behind this sheet.
    var asked by rememberSaveable { mutableStateOf<String?>(null) }
    var consentFor by rememberSaveable { mutableStateOf<String?>(null) }
    var agreed by rememberSaveable { mutableStateOf<String?>(null) }
    fun registerSelf(sp: String) { if (sp in speakers) { vm.registerSelfVoice(sp); change { handle(sp) } } }
    LaunchedEffect(voiceOn, asked) {
        val sp = asked ?: return@LaunchedEffect
        when (SpeakerDraft.selfTap(voiceOn)) {
            SpeakerDraft.SelfTap.WAIT -> return@LaunchedEffect
            SpeakerDraft.SelfTap.CONSENT -> consentFor = sp
            SpeakerDraft.SelfTap.REGISTER -> registerSelf(sp)
        }
        asked = null
    }
    LaunchedEffect(voiceOn, agreed) { if (voiceOn == true) agreed?.let { agreed = null; registerSelf(it) } }
    consentFor?.let { sp -> io.github.stopthinkingman.kirok.ui.voice.VoiceConsentSheet { yes -> consentFor = null; if (yes) agreed = sp } }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    GtBottomSheet(close, if (single) "이름과 목소리" else "화자 관리", sheet) {
        val fields = remember { mutableMapOf<String, FocusRequester>() }
        var settled by remember { mutableStateOf(false) }
        // The lines that come and go are in a box of their own. As neighbours of a field they moved it below its own
        // button and took the cursor out of it.
        Column {
            if (draft.dropped) Text(SpeakerDraft.DROPPED, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (autos.isNotEmpty()) Text(if (again.keys.any { it in ai && it in seen }) SpeakerDraft.GUESS_NOTE else SpeakerDraft.AUTO_NOTE, style = MaterialTheme.typography.bodySmall)
        }
        seen.forEach { sp -> key(sp) { Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
            val name = draft.value(sp, aliases)
            val (n, ms) = stats[sp] ?: (0 to 0L)
            val voice = facts[sp]?.let { VoiceStatus.line(it, name, registered) }
            Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
                Text("${SpeakerLabels.display(sp, defaults)} · 발화 ${n}개 · ${TranscriptFormatter.timestamp(ms)}", style = MaterialTheme.typography.labelMedium)
                val guess = autos[sp]
                if (guess != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(guess.by, Modifier.align(androidx.compose.ui.Alignment.CenterVertically), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    if (guess.asks && voice?.canTry != true || guess.undo) AssistChip(
                        { if (guess.undo) change { undo(sp) } else { change { handle(sp) }; vm.saveAliases(mapOf(sp to name)) } },
                        { Text(if (guess.undo) "되돌리기" else "맞아요") },
                    )
                }
                val sv = voiceFor[sp]
                val candidate = if (sp in candidates) sv?.matchedProfileId?.let { profilesById[it] } else null
                if (candidate != null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AssistChip({ vm.acceptVoiceCandidate(sp, candidate.id); change { handle(sp) } }, { Text(SpeakerDraft.maybe(candidate.name, candidate.isSelf)) })
                        TextButton({ vm.rejectVoiceCandidate(sp) }) { Text("아니에요") }
                    }
                }
            }
            if (single) SpeakerSaid(remember(eff, sp) { SpeakerStrip.said(eff, sp) }, play)
            val edit = rememberNameEdit(name)
            OutlinedTextField(
                edit.value(name), { t -> edit.typed(t, 30).let { if (it != name) change { type(sp, it, aliases) } } },
                Modifier.fillMaxWidth().focusRequester(fields.getOrPut(sp) { FocusRequester() }).onFocusChanged { if (it.isFocused) change { focus(sp) } },
                singleLine = true, placeholder = { Text(SpeakerLabels.display(sp, defaults)) },
                trailingIcon = if (single) null else ({ TextButton({ change { copy(target = sp) } }) { Text(if (target == sp) "선택됨" else "선택") } }),
            )
            // In a box of its own as well: its words and buttons change while names are typed.
            Column {
                Text(voice?.text.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (voice?.canTry == true) TextButton({ change { handle(sp) }; vm.saveAliases(mapOf(sp to name)) }) { Text("목소리 기억하기") }
                    TextButton({ asked = sp }) { Text("내 목소리로 등록") }
                }
            }
            val others = speakers.filter { it != sp }
            if (!single && others.isNotEmpty() && n <= 5) Row(Modifier.horizontalScroll(rememberScrollState())) {
                others.forEach { o ->
                    TextButton({ change { merge(sp, o, SpeakerLabels.display(o, defaults), aliases) } }) {
                        val mergeLabel = draft.value(o, aliases).ifBlank { defaults[o].orEmpty() }
                        Text("$mergeLabel${waGwa(mergeLabel)} 합치기")
                    }
                }
            }
        } } }
        // The cursor goes back to the speaker it was with, once the fields are there, and when a line above a field came or went.
        LaunchedEffect(speakers, autos.keys, candidates) {
            val sp = draft.field ?: return@LaunchedEffect
            if (!settled) {
                // A keyboard that comes while the sheet still moves can leave it halfway below the screen.
                snapshotFlow { sheet.isVisible && sheet.currentValue == sheet.targetValue }.first { it }
                delay(400); settled = true
            }
            runCatching { fields[sp]?.requestFocus() }
        }
        Text("자주 쓰는 이름", style = MaterialTheme.typography.labelMedium)
        if (!single) target?.let { Text("누르면 ‘선택됨’인 ${SpeakerLabels.display(it, defaults)} 칸에 들어갑니다", style = MaterialTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            presets.forEach { p -> AssistChip({ target?.let { sp -> change { type(sp, p, aliases) } } }, { Text(p) }) }
        }
        VoiceFooter()
        Button({
            held.kept(transcriptKey, speakers).let { vm.saveAliases(it.toSave(), shown = it.untouched(aliases, seen)) }
            close()
        }, Modifier.fillMaxWidth()) { Text("저장") }
        if (single && speakers.size > 1) TextButton(onAll, Modifier.fillMaxWidth()) { Text("모든 화자 보기") }
    }
}

/**
 * 정리본 (§6.4): read-only polished text. With a v0.3 bridge the PC polishes in batches (stored, resumable); otherwise
 * the on-device "빠른 정리" removes fillers and repeats (display only). Search, Ask, summaries and SRT keep the original.
 */
/** What saving a name does to the voice now, with the button that is missing for it. */
@Composable
private fun VoiceFooter() {
    val g = LocalContext.current.graph
    val settings = g.settings.settings.collectAsState(null).value ?: return
    val spec = io.github.stopthinkingman.kirok.voice.VoiceModels.byId(settings.voiceModelId) ?: io.github.stopthinkingman.kirok.voice.VoiceModels.default
    val model by remember(spec.id) { g.voiceModels.observe(spec) }.collectAsState(initial = null)
    val line = io.github.stopthinkingman.kirok.voice.VoiceMessages.footer(settings.voiceIdEnabled, model)
    var consent by rememberSaveable { mutableStateOf(false) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(line.text, Modifier.align(androidx.compose.ui.Alignment.CenterVertically), style = MaterialTheme.typography.bodySmall)
        line.action?.let { a ->
            TextButton({
                when (a) {
                    io.github.stopthinkingman.kirok.voice.VoiceMessage.Action.TURN_ON -> consent = true
                    io.github.stopthinkingman.kirok.voice.VoiceMessage.Action.DOWNLOAD -> g.voiceLearner.installModel()
                }
            }) { Text(a.label) }
        }
    }
    if (consent) io.github.stopthinkingman.kirok.ui.voice.VoiceConsentSheet { consent = false }
}

@Composable
fun PolishedView(
    eff: List<EffectiveUtterance>, aliases: Map<String, String>, vm: DetailViewModel, onSeek: (Long) -> Unit,
    guessCount: Int = 0, onGuess: () -> Unit = {}, back: () -> Unit,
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
            TranscriptViewChips(2, guessCount, back, onGuess, {})
            if (bridge) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(!quick, { quick = false }, { Text("PC 정리 ${(coverage * 100).toInt()}%") })
                FilterChip(quick, { quick = true }, { Text("빠른 정리(기기)") })
            }
            val p = progress
            when {
                quick -> Text(
                    if (bridge) "이 기기에서 추임새·반복만 지운 미리 보기입니다." else "PC 브리지가 없어 이 기기에서 추임새·반복만 지웁니다. 품질은 낮습니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
                p != null -> Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator({ if (p.totalBatches == 0) 0f else p.doneBatches / p.totalBatches.toFloat() }, Modifier.weight(1f))
                    Text("${p.doneBatches}/${p.totalBatches}", style = MaterialTheme.typography.labelSmall)
                    TextButton(vm::cancelPolish) { Text("멈추기") }
                }
                coverage < 1f -> {
                    Text("PC 구독 AI로 추임새·반복·말더듬만 정리합니다(비용 0원). 중간에 끊겨도 이어서 합니다.", style = MaterialTheme.typography.bodySmall)
                    Button({ vm.startPolish(eff) }) { Text(if (coverage > 0f) "이어서 정리하기" else "정리본 만들기") }
                }
                else -> Text("읽기용입니다. 검색·질문·요약은 원문(교정본)을 씁니다.", style = MaterialTheme.typography.bodySmall)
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
