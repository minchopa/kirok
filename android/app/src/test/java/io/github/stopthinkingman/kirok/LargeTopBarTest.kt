package io.github.stopthinkingman.kirok

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBarState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.unit.Density
import io.github.stopthinkingman.kirok.ui.components.LargeTopBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The large title keeps its collapsed share, not its pixels, when the display density changes. */
@OptIn(ExperimentalMaterial3Api::class)
class LargeTopBarTest {
    private fun moved(from: Float, to: Float, collapsed: Float): TopAppBarState {
        @Suppress("UNCHECKED_CAST")
        fun saver(d: Float) = LargeTopBar.saver(Density(d)) as Saver<TopAppBarState, Any>
        val saved = with(saver(from)) { SaverScope { true }.save(LargeTopBar.state(Density(from), collapsed, 90f)) }
        return saver(to).restore(saved!!)!!
    }

    @Test fun `the bar is never higher or lower than its limits after a density change`() {
        for (from in listOf(1.5f, 2f, 2.625f, 3.75f)) for (to in listOf(1.5f, 2f, 2.625f, 3.75f)) for (part in listOf(0f, .4f, 1f)) {
            val s = moved(from, to, part)
            assertEquals(-88f * to, s.heightOffsetLimit, .01f)
            assertEquals(part, s.collapsedFraction, .001f)
            assertTrue("$from to $to", s.heightOffset - s.heightOffsetLimit >= 0f)
            assertEquals(90f * to, s.contentOffset, .01f)
        }
    }

    @Test fun `collapsed is exactly nothing left`() {
        val s = moved(2f, 1.5f, 1f)
        assertEquals(s.heightOffsetLimit, s.heightOffset, 0f)
    }

    /** Material's own state is the one that crashes. */
    @Test fun `no other place makes this behavior`() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val users = root.walk().filter { it.extension == "kt" && "exitUntilCollapsedScrollBehavior(" in it.readText() }.map { it.name }.toList()
        assertEquals(listOf("LargeTopBar.kt"), users)
    }
}
