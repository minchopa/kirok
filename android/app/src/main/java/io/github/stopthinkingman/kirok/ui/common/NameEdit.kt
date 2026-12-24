package io.github.stopthinkingman.kirok.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

/** Where the cursor is in a name that is held elsewhere. It outlives a new activity; a name that changed by other means has it at its end. */
class NameEdit(private val state: MutableState<TextFieldValue>) {
    fun value(name: String): TextFieldValue = state.value.takeIf { it.text == name } ?: atEnd(name)

    /** What was typed, at most [max] letters. */
    fun typed(value: TextFieldValue, max: Int): String {
        val text = value.text.take(max)
        state.value = if (text == value.text) value else TextFieldValue(text, TextRange(minOf(value.selection.end, text.length)))
        return text
    }

    companion object {
        fun atEnd(name: String) = TextFieldValue(name, TextRange(name.length))
    }
}

@Composable
fun rememberNameEdit(name: String): NameEdit = NameEdit(rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(NameEdit.atEnd(name)) })
