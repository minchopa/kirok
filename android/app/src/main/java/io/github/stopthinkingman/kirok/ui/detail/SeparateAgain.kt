package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton

/** "화자 수가 실제와 다른가요? [다시 나누기]" above a transcript whose speakers were found on this phone. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun SeparateAgainRow(vm: DetailViewModel, speakers: Int, durationMs: Long) {
    val line by vm.separationAgain.collectAsState()
    var open by rememberSaveable { mutableStateOf(false) }
    val now = line ?: return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(now.text, Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall)
        now.action?.let { action ->
            TextButton({ if (action == SeparationRules.Action.AGAIN) open = true else vm.separate(action) }) { Text(action.label) }
        }
    }
    if (open) {
        var people by rememberSaveable { mutableIntStateOf(SeparationRules.suggested(speakers)) }
        GtBottomSheet({ open = false }, "몇 명이 말했나요?", actions = {
            GtButton("${people}명으로 다시 나누기", { open = false; vm.separateAgain(people) }, Modifier.fillMaxWidth())
        }) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DiarizeJobs.PEOPLE.forEach { n -> FilterChip(people == n, { people = n }, { Text("${n}명") }) }
            }
            Text(SeparationRules.againText(durationMs), style = MaterialTheme.typography.bodyMedium)
            Text(SeparationRules.AGAIN_SUMMARY, style = MaterialTheme.typography.bodySmall)
        }
    }
}
