@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.glossary

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.db.GlossaryTermEntity
import io.github.stopthinkingman.kirok.data.glossary.GlossaryFull
import io.github.stopthinkingman.kirok.data.glossary.GlossaryRules
import io.github.stopthinkingman.kirok.data.guess.TermSuggestRules
import io.github.stopthinkingman.kirok.data.guess.TermSuggestStore
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.GtBackButton
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtFit
import io.github.stopthinkingman.kirok.ui.components.GtIconButton
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtScaffold
import io.github.stopthinkingman.kirok.ui.components.GtSearchField
import io.github.stopthinkingman.kirok.ui.components.GtSwitch
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 설정 > 용어집 (§6.6): search, add/edit, bulk paste, text export/import. */
@Composable
fun GlossaryScreen(back: () -> Unit, seed: String? = null) {
    val context = LocalContext.current
    val store = context.graph.glossary
    val scope = rememberCoroutineScope()
    val terms by store.observe().collectAsState(initial = emptyList())
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<GlossaryTermEntity?>(seed?.let { GlossaryTermEntity(term = it) }) }
    var bulk by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    fun toast(t: String) = Toast.makeText(context, t, Toast.LENGTH_SHORT).show()
    // M2 단어 등록 추천: registered only when the user taps [등록]; the notice is shown once before the first one.
    val suggestStore = context.graph.termSuggestions
    val suggestionRows by suggestStore.observe().collectAsState(initial = emptyList())
    val suggestions = remember(suggestionRows) { TermSuggestStore.shown(suggestionRows) }
    val appSettings by context.graph.settings.settings.collectAsState(initial = null)
    var noticeFor by remember { mutableStateOf<Long?>(null) }
    fun register(id: Long) = scope.launch {
        context.graph.settings.setTermNoticeShown()
        when (val r = suggestStore.add(id)) {
            TermSuggestStore.AddResult.Added -> toast("용어집에 등록했습니다")
            TermSuggestStore.AddResult.TooManyMisheard -> toast(TermSuggestStore.TOO_MANY_MISHEARD)
            is TermSuggestStore.AddResult.Full -> toast(r.message)
            TermSuggestStore.AddResult.Missing -> Unit
        }
    }
    fun importText(text: String) = scope.launch {
        val (added, skipped) = store.addAll(GlossaryRules.parseLines(text))
        toast("${added}개 추가" + if (skipped > 0) " · 상한(${GlossaryRules.MAX_TERMS}개)으로 ${skipped}개 제외" else "")
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(GlossaryRules.exportText(store.all()).toByteArray()) }
                }
            }.onSuccess { toast("내보냈습니다") }.onFailure { toast("내보내지 못했습니다") }
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val text = runCatching {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes().take(512 * 1024).toByteArray().decodeToString() }
                }
            }.getOrNull()
            if (text == null) toast("파일을 읽지 못했습니다") else importText(text)
        }
    }
    val shown = remember(terms, query) {
        if (query.isBlank()) terms
        else terms.filter { t -> t.term.contains(query, true) || t.misheard.orEmpty().contains(query, true) || t.note.orEmpty().contains(query, true) }
    }
    GtScaffold("용어집", navigationIcon = { GtBackButton(back) }, actions = {
        GtIconButton(GtIcons.add, "추가", { editing = GlossaryTermEntity(term = "") })
        androidx.compose.foundation.layout.Box {
            GtIconButton(GtIcons.moreVert, "더보기", { menu = true })
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("여러 줄 붙여 넣기") }, { menu = false; bulk = true })
                DropdownMenuItem({ Text("텍스트로 내보내기") }, { menu = false; exporter.launch("용어집.txt") })
                DropdownMenuItem({ Text("텍스트 가져오기") }, { menu = false; importer.launch(arrayOf("text/*")) })
            }
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).gtContentWidth(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                Text(
                    "${terms.size} / ${GlossaryRules.MAX_TERMS}개 · 전사(Gemini·MAI)에는 용어가, 요약·질문·정리본에는 잘못 들리는 표기와 설명까지 전달됩니다. " +
                        "용어집을 바꿔도 이미 전사한 녹음은 다시 전사하지 않으며, 새 전사부터 적용됩니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
                GtSearchField(query, { query = it }, "용어 검색", Modifier.padding(vertical = 8.dp))
            }
            if (suggestions.isNotEmpty()) {
                item {
                    Text("추천 ${suggestions.size}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
                    Text("직접 고친 말에서 찾은 단어입니다. 등록을 누른 것만 용어집에 들어갑니다.", style = MaterialTheme.typography.bodySmall)
                }
                items(suggestions, key = { "s" + it.id }) { sg ->
                    val answers: @Composable () -> Unit = {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton({ if (appSettings?.termNoticeShown == true) register(sg.id) else noticeFor = sg.id }) { Text("등록") }
                            TextButton({ scope.launch { suggestStore.reject(sg.id) } }) { Text("거절") }
                        }
                    }
                    GtFit(260.dp) { stacked ->
                        Column {
                            GtListRow("${sg.misheard} → ${sg.term}", trailing = answers.takeUnless { stacked })
                            if (stacked) answers()
                        }
                    }
                }
            }
            items(shown, key = { it.id }) { t ->
                val mis = GlossaryRules.misheard(t)
                GtListRow(
                    (if (t.pinned) "📌 " else "") + t.term,
                    subtitle = listOfNotNull(mis.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "← "), t.note).joinToString(" · ").ifEmpty { null },
                    onClick = { editing = t },
                )
            }
            if (terms.isEmpty()) item { Text("아직 용어가 없어요. 사람 이름, 회사·제품명, 전문 용어를 추가하면 전사와 요약이 정확해집니다.") }
        }
    }
    editing?.let { e ->
        var term by remember(e) { mutableStateOf(e.term) }
        var mis by remember(e) { mutableStateOf(GlossaryRules.misheard(e).joinToString(", ")) }
        var note by remember(e) { mutableStateOf(e.note.orEmpty()) }
        var pinned by remember(e) { mutableStateOf(e.pinned) }
        GtBottomSheet({ editing = null }, if (e.id == 0L) "용어 추가" else "용어 편집") {
            OutlinedTextField(term, { term = it.take(GlossaryRules.MAX_TERM) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("용어 (올바른 표기)") })
            OutlinedTextField(mis, { mis = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("잘못 들리는 표기 (쉼표로 구분, 최대 5개)") })
            OutlinedTextField(note, { note = it.take(GlossaryRules.MAX_NOTE) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("설명 (선택, 60자)") })
            GtListRow("항상 전달 (고정)", subtitle = "전사문에 나오지 않아도 요약·질문에 보냅니다") { GtSwitch(pinned, { pinned = it }) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({
                    val clean = GlossaryRules.clean(term, mis.split(',', '，'), note, pinned, e.id, e.createdAtMs) ?: return@Button
                    scope.launch {
                        try { store.save(clean); editing = null } catch (x: GlossaryFull) { toast(x.message.orEmpty()) }
                    }
                }, enabled = term.isNotBlank()) { Text("저장") }
                if (e.id != 0L) TextButton({ scope.launch { store.delete(e.id); editing = null } }) { Text("삭제", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
    noticeFor?.let { id ->
        GtConfirmDialog(
            "용어집에 등록", TermSuggestRules.NOTICE, "등록",
            { register(id); noticeFor = null }, { noticeFor = null },
            icon = GtIcons.info, destructive = false,
        )
    }
    if (bulk) {
        var text by remember { mutableStateOf("") }
        val parsed = remember(text) { GlossaryRules.parseLines(text) }
        GtBottomSheet({ bulk = false }, "여러 줄 붙여 넣기") {
            Text("한 줄에 하나씩. `용어 | 잘못 들리는 표기, 표기2 | 설명` 형식도 됩니다.", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 160.dp))
            Button({ importText(text); bulk = false }, enabled = parsed.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("${parsed.size}개 추가") }
        }
    }
}
