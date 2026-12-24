package io.github.stopthinkingman.kirok

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.stopthinkingman.kirok.ui.common.NameEdit
import org.junit.Assert.assertEquals
import org.junit.Test

class NameEditTest {
    private val edit = NameEdit(mutableStateOf(NameEdit.atEnd("가람")))

    @Test fun `the cursor is where it was, and at the end of a name that came from elsewhere`() {
        assertEquals(TextRange(2), edit.value("가람").selection)
        assertEquals("가나람", edit.typed(TextFieldValue("가나람", TextRange(2)), 30))
        assertEquals("in the middle", TextRange(2), edit.value("가나람").selection)
        assertEquals("another name, from a button", TextRange(4), edit.value("다온이네").selection)
        assertEquals("the old cursor does not reach past a shorter name", TextRange(1), edit.value("나").selection)
    }

    @Test fun `a long name is cut and the cursor stays inside`() {
        assertEquals("가나다", edit.typed(TextFieldValue("가나다라마", TextRange(5)), 3))
        assertEquals(TextFieldValue("가나다", TextRange(3)), edit.value("가나다"))
    }
}
