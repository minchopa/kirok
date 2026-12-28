@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import kotlinx.coroutines.delay

@Composable
fun NoteSheet(initial: String, vm: DetailViewModel, close: () -> Unit) {
    var note by remember { mutableStateOf(initial) }
    var saved by remember { mutableStateOf(initial) }
    fun flush() {
        if (saved != note) {
            vm.setNote(note)
            saved = note
        }
    }
    LaunchedEffect(note) { delay(500); flush() }
    DisposableEffect(Unit) {
        val done = vm.editing(io.github.stopthinkingman.kirok.data.library.WebEdit.NOTE)
        onDispose { flush(); done() }
    }
    GtBottomSheet(close, "내 메모") {
        OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth(), minLines = 5,
            supportingText = { Text(if (saved == note) "자동 저장" else "저장 중…") })
    }
}
