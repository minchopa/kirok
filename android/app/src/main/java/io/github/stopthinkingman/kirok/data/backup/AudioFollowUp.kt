package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.budget.NetworkRoute
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy

/**
 * What a backup run with audio left over arms. [timedOut]: it stopped at its time limit; [held]: files wait for the
 * network. With neither (the PC refused the audio) nothing is armed: the next run would only be refused again, every minute.
 */
data class AudioFollowUp(val timedOut: Boolean, val held: Boolean) {
    /** One run when the needed network comes up. */
    val onNetwork: Boolean get() = timedOut || held

    /** One more run in a minute: more to send, or the network came back while the run was ending. */
    fun soon(routeNow: NetworkRoute, wifiOnly: Boolean): Boolean =
        timedOut || held && UploadPolicy.unmeteredAllowed(routeNow, wifiOnly)
}
