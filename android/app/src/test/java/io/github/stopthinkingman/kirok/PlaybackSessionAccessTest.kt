package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.playback.PlaybackRules
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlaybackSessionAccessTest {
    private fun allowed(
        ownUid: Boolean = false,
        privilegedUid: Boolean = false,
        packageMatchesUid: Boolean = false,
        trusted: Boolean = false,
        mediaNotification: Boolean = false,
        automotive: Boolean = false,
        autoCompanion: Boolean = false,
    ) = PlaybackRules.mayConnect(
        ownUid = ownUid,
        privilegedUid = privilegedUid,
        packageMatchesUid = packageMatchesUid,
        trusted = trusted,
        mediaNotification = mediaNotification,
        automotive = automotive,
        autoCompanion = autoCompanion,
    )

    @Test fun `own app controllers and the media notification controller connect`() {
        assertTrue(allowed(ownUid = true))
        assertTrue(allowed(packageMatchesUid = true, mediaNotification = true))
    }

    @Test fun `privileged system controllers connect even when their package is not queryable`() {
        assertTrue(allowed(privilegedUid = true))
        assertFalse(allowed(privilegedUid = false, trusted = false))
    }

    @Test fun `trusted and legacy auto controllers connect only for their own uid`() {
        for (flag in listOf("trusted", "automotive", "autoCompanion")) {
            val pass = when (flag) {
                "trusted" -> allowed(packageMatchesUid = true, trusted = true)
                "automotive" -> allowed(packageMatchesUid = true, automotive = true)
                else -> allowed(packageMatchesUid = true, autoCompanion = true)
            }
            val spoofed = when (flag) {
                "trusted" -> allowed(trusted = true)
                "automotive" -> allowed(automotive = true)
                else -> allowed(autoCompanion = true)
            }
            assertTrue(flag, pass)
            assertFalse("$flag without package ownership", spoofed)
        }
    }

    @Test fun `untrusted other apps are rejected`() {
        assertFalse(allowed(packageMatchesUid = true))
        assertFalse(allowed())
        assertFalse(allowed(trusted = true, mediaNotification = true, automotive = true, autoCompanion = true))
    }

    @Test fun `onConnect uses the pure access rule before accepting`() {
        val source = File("src/main/java/io/github/stopthinkingman/kirok/playback/PlaybackService.kt").readText()
        val onConnect = source.substringAfter("override fun onConnect").substringBefore("override fun onCustomCommand")
        val ruleAt = onConnect.indexOf("PlaybackRules.mayConnect(")
        val acceptAt = onConnect.indexOf("AcceptedResultBuilder")
        assertTrue("onConnect must use the pure rule", ruleAt >= 0)
        assertTrue("onConnect must reject untrusted connections", "MediaSession.ConnectionResult.reject()" in onConnect)
        assertTrue("rule must run before accepting", ruleAt < acceptAt)
    }
}
