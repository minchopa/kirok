package io.github.stopthinkingman.kirok.ui.ask

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import io.github.stopthinkingman.kirok.network.bridge.ProviderNames
import io.github.stopthinkingman.kirok.ui.components.GtChip
import io.github.stopthinkingman.kirok.ui.theme.GtSpace

enum class AskProvider(val label: String, val wire: String) {
    AUTO("자동", ""),
    AGY(ProviderNames.AGY, "agy"),
    CLAUDE(ProviderNames.CLAUDE, "claude"),
    CODEX(ProviderNames.CODEX, "codex"),
}

@Composable
fun AskProviderChips(selected: AskProvider, onSelect: (AskProvider) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(GtSpace.sm), verticalAlignment = Alignment.CenterVertically) {
        AskProvider.entries.forEach { option ->
            GtChip(option.label, selected == option, onClick = { onSelect(option) })
        }
    }
}
