package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.recorder.RecordTile
import io.github.stopthinkingman.kirok.recorder.RecorderService.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

class RecordTileTest {
    private fun tap(running: Boolean, status: Status = Status.IDLE, introduced: Boolean = true, microphone: Boolean = true) =
        RecordTile.tap(running, status, introduced, microphone)

    @Test fun startsAndStops() {
        assertEquals(RecordTile.Tap.START, tap(false))
        for (s in listOf(Status.STARTING, Status.RECORDING, Status.PAUSED)) assertEquals(RecordTile.Tap.STOP, tap(true, s))
        // A second tap while it is being saved does nothing.
        assertEquals(RecordTile.Tap.NOTHING, tap(true, Status.SAVING))
    }

    @Test fun whatHasToBeAskedFirstIsAskedInTheApp() {
        assertEquals(RecordTile.Tap.OPEN_APP, tap(false, introduced = false))
        assertEquals(RecordTile.Tap.OPEN_APP, tap(false, microphone = false))
        // A recording that runs can always be stopped.
        assertEquals(RecordTile.Tap.STOP, tap(true, Status.RECORDING, introduced = false, microphone = false))
    }

    @Test fun onlyTheSystemBindsTheTileAndNobodyElseOpensItsActivity() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        fun named(tag: String, name: String) = doc.getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as Element } }.single { it.getAttribute("android:name") == name }
        val service = named("service", ".recorder.RecordTileService")
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", service.getAttribute("android:permission"))
        assertEquals("android.service.quicksettings.action.QS_TILE", (service.getElementsByTagName("action").item(0) as Element).getAttribute("android:name"))
        val activity = named("activity", ".recorder.RecordTileActivity")
        assertEquals("false", activity.getAttribute("android:exported"))
        // Not Theme.NoDisplay: that one has to finish before it is on the screen, too early for the microphone service.
        assertTrue(activity.getAttribute("android:theme").contains("Translucent"))
    }
}
