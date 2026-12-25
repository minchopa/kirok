@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package io.github.stopthinkingman.kirok.ui.organize

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import io.github.stopthinkingman.kirok.data.organize.TagOps
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.GtBackButton
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtScaffold
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.ui.components.namedByRow
import kotlinx.coroutines.launch

/** 설정 > 태그 (§6.8): usage counts, rename, merge, delete — one transaction over `recordings.tags`. */
@Composable
fun TagsScreen(back: () -> Unit) {
    val context = LocalContext.current
    val g = context.graph
    val scope = rememberCoroutineScope()
    val raw by g.db.recordings().observeAllTags().collectAsState(initial = emptyList())
    val counts = remember(raw) { TagOps.counts(raw) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var action by remember { mutableStateOf("") }
    fun toast(n: Int) = Toast.makeText(context, "녹음 ${n}개를 고쳤습니다", Toast.LENGTH_SHORT).show()
    GtScaffold("태그", navigationIcon = { GtBackButton(back) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).gtContentWidth(), contentPadding = PaddingValues(16.dp)) {
            item {
                Text("태그를 골라 이름을 바꾸거나 합치거나 지울 수 있어요. 녹음은 지워지지 않습니다.", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ action = "rename" }, enabled = selected.size == 1) { Text("이름 바꾸기") }
                    TextButton({ action = "merge" }, enabled = selected.size >= 2) { Text("합치기") }
                    TextButton({ action = "delete" }, enabled = selected.isNotEmpty()) { Text("삭제", color = MaterialTheme.colorScheme.error) }
                }
            }
            items(counts, key = { it.first }) { (tag, n) ->
                GtListRow("#$tag", value = "${n}개", onClick = { selected = if (tag in selected) selected - tag else selected + tag }, trailing = {
                    Checkbox(tag in selected, { on -> selected = if (on) selected + tag else selected - tag }, Modifier.namedByRow())
                })
            }
            if (counts.isEmpty()) item { Text("아직 태그가 없어요. 녹음 상세에서 태그를 붙일 수 있습니다.") }
        }
    }
    when (action) {
        "rename", "merge" -> {
            var to by remember { mutableStateOf(if (action == "rename") selected.firstOrNull().orEmpty() else selected.maxByOrNull { t -> counts.firstOrNull { it.first == t }?.second ?: 0 }.orEmpty()) }
            GtBottomSheet({ action = "" }, if (action == "rename") "태그 이름 바꾸기" else "태그 ${selected.size}개 합치기") {
                Text(selected.joinToString(" ") { "#$it" } + " →", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(to, { to = it.take(30) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("새 태그 이름") })
                Button({
                    val from = selected
                    scope.launch { toast(g.organize.mergeTags(from, to)); selected = emptySet(); action = "" }
                }, enabled = to.isNotBlank()) { Text("적용") }
            }
        }
        "delete" -> GtConfirmDialog("태그 ${selected.size}개를 삭제할까요?", "녹음에서 태그만 빠지고 녹음은 그대로입니다.", "삭제", {
            val tags = selected
            scope.launch {
                var n = 0
                tags.forEach { t -> n += g.organize.deleteTag(t) }
                toast(n); selected = emptySet(); action = ""
            }
        }, { action = "" })
    }
}
