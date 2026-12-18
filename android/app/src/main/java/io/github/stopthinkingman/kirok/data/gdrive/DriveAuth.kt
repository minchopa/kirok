package io.github.stopthinkingman.kirok.data.gdrive

import android.app.PendingIntent

/** Scope strings in one place: the U-1 decision (`drive.file` → `drive.appdata`) changes only this line. */
object DriveScopes {
    const val BACKUP = "https://www.googleapis.com/auth/drive.file"
}

/**
 * Google Drive authorization behind one interface (§3.1): the worker and the engine only ask for a token; the Play
 * services implementation (and any future one) stays replaceable without touching backup or restore code.
 * Tokens are never stored by the app, never logged and never put in exceptions or notifications.
 */
interface DriveAuth {
    /** Token without a screen. When user consent is needed the result is [TokenResult.NeedsUser]. */
    suspend fun token(): TokenResult
    /** Clears the cached token after a 401 (clearToken). */
    suspend fun invalidate(token: String)
    /** Revokes access (revokeAccess). Drive files are not deleted. */
    suspend fun disconnect()
}

sealed class TokenResult {
    data class Ok(val token: String) : TokenResult() {
        override fun toString(): String = "Ok(***)"
    }
    data class NeedsUser(val intent: PendingIntent?) : TokenResult()
    data class Unavailable(val reason: String) : TokenResult()
}
