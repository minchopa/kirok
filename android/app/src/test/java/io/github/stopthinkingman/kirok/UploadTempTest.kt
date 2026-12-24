package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.UploadTemp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Copies of a recording that a killed process left are gone after the next start, and only those. */
class UploadTempTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `what a killed process left goes, what this one uses stays`() {
        val before = UploadTemp(tmp.root, "aaaaaaaa")
        // Killed while converting (both files) and while sending (the converted one).
        val left = listOf(before.create(".ogg"), before.create(".audio"), before.create(".ogg"))
        val now = UploadTemp(tmp.root, "bbbbbbbb")
        // WorkManager started the transcription again before the sweep.
        val used = listOf(now.create(".audio"), now.create(".ogg"))
        assertEquals(3, now.sweep())
        assertTrue(left.none(File::exists)); assertTrue(used.all(File::exists))
        assertEquals(0, now.sweep())
    }

    @Test fun `files of older versions go, everything else in the cache folder stays`() {
        val old = listOf("stt123456789.ogg", "stt-98765.audio").map { tmp.newFile(it) }
        val keep = listOf("stt.ogg", "sttmeeting1.ogg", "stt12.m4a", "recording.ogg", "stt12.ogg.txt").map { tmp.newFile(it) } +
            File(tmp.newFolder("stt-pcm"), "stt12.ogg").apply { createNewFile() } + File(tmp.newFolder("exports"), "stt1.audio").apply { createNewFile() }
        assertEquals(2, UploadTemp(tmp.root).sweep())
        assertTrue(old.none(File::exists)); assertTrue(keep.all(File::exists))
    }

    @Test fun `nothing there is no error`() = assertEquals(0, UploadTemp(File(tmp.root, "none")).sweep())
}
