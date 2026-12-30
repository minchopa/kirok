@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.stopthinkingman.kirok.ui.trash

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.KirokApp
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.GtBackButton
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtScaffold
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.ui.theme.Gt
import kotlinx.coroutines.launch

/** 설정 > 휴지통: what was deleted on the phone or on the web, for 30 days. */
@Composable
fun TrashScreen(back: () -> Unit) {
    val context = LocalContext.current
    val g = context.graph
    val app = context.applicationContext as KirokApp
    val heads by g.db.recordings().observeTombstones().collectAsState(initial = null)
    val rows = remember(heads) { heads.orEmpty().filter(RecordingDeleter::inTrash).sortedByDescending { it.deletedAtMs } }
    var picked by rememberSaveable { mutableStateOf<Long?>(null) }
    var wipe by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) { runCatching { g.deletes.purgeExpired() } }
    GtScaffold("휴지통", navigationIcon = { GtBackButton(back) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).gtContentWidth(), contentPadding = PaddingValues(16.dp)) {
            item {
                Text(
                    "지운 녹음은 전사문·요약·메모와 함께 30일 동안 여기에 남았다가 완전히 삭제됩니다. 기기의 원본 녹음 파일은 지우지 않습니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            items(rows, key = { it.id }) { r ->
                val days = RecordingDeleter.daysLeft(r.deletedAtMs ?: 0, System.currentTimeMillis())
                GtListRow(
                    r.title ?: r.displayName,
                    subtitle = if (days > 0) "${days}일 뒤 완전히 삭제" else "곧 완전히 삭제",
                    chevron = true, onClick = { picked = r.id },
                )
            }
            if (heads != null && rows.isEmpty()) item { Text("휴지통이 비어 있습니다.", Modifier.padding(top = 16.dp)) }
        }
    }
    rows.firstOrNull { it.id == picked }?.let { r ->
        GtBottomSheet({ picked = null }, r.title ?: r.displayName) {
            // In the app's scope: leaving the screen right after the press must not leave it half done.
            GtListRow("복원", onClick = { picked = null; app.appScope.launch { g.deletes.restore(listOf(r.id)) } })
            GtListRow("지금 영구 삭제", titleColor = Gt.colors.error, onClick = { picked = null; wipe = r.id })
        }
    }
    wipe?.let { id ->
        GtConfirmDialog("완전히 지울까요?", "전사문과 요약, 메모를 되돌릴 수 없습니다. 원본 녹음 파일은 그대로입니다.", "지우기", {
            wipe = null
            app.appScope.launch { g.deletes.purgeNow(listOf(id)) }
        }, { wipe = null }, destructive = true)
    }
}
