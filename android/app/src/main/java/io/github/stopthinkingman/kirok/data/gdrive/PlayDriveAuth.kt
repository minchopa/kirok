package io.github.stopthinkingman.kirok.data.gdrive

import android.accounts.Account
import android.content.Context
import android.content.Intent
import io.github.stopthinkingman.kirok.network.gdrive.DriveErrors
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Google Drive authorization through Play services `AuthorizationClient` (GDRIVE_BACKUP_PLAN §2.2, §3.1). No OAuth
 * client ID is embedded: the Cloud Console matches package name + SHA-1. No token is stored by the app (Play services
 * caches it) and no token, account email or auth error detail is logged or put into exceptions.
 */
class PlayDriveAuth(
    context: Context,
    private val accountEmail: suspend () -> String? = { null },
) : DriveAuth {
    private val context: Context = context.applicationContext

    private fun playAvailable(): Boolean =
        GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    private suspend fun request(): AuthorizationRequest {
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DriveScopes.BACKUP)))
        val email = runCatching { accountEmail() }.getOrNull()?.trim()
        if (!email.isNullOrEmpty()) builder.setAccount(Account(email, "com.google"))
        return builder.build()
    }

    override suspend fun token(): TokenResult {
        if (!playAvailable()) return TokenResult.Unavailable(DriveErrors.NO_GMS)
        return try {
            val result = Identity.getAuthorizationClient(context).authorize(request()).awaitTask()
            val token = result.accessToken
            if (!result.hasResolution() && !token.isNullOrBlank()) TokenResult.Ok(token)
            else TokenResult.NeedsUser(if (result.hasResolution()) result.pendingIntent else null)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            authExceptionResult(apiStatusCode(e))
        }
    }

    override suspend fun invalidate(token: String) {
        if (!playAvailable()) return
        runCatching {
            Identity.getAuthorizationClient(context)
                .clearToken(ClearTokenRequest.builder().setToken(token).build())
                .awaitTask()
        }
    }

    override suspend fun disconnect() {
        if (!playAvailable()) return
        runCatching {
            val builder = RevokeAccessRequest.builder().setScopes(listOf(Scope(DriveScopes.BACKUP)))
            val email = runCatching { accountEmail() }.getOrNull()?.trim()
            if (!email.isNullOrEmpty()) builder.setAccount(Account(email, "com.google"))
            Identity.getAuthorizationClient(context).revokeAccess(builder.build()).awaitTask()
        }
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnCompleteListener { task ->
            if (!cont.isActive) return@addOnCompleteListener
            if (task.isSuccessful) {
                @Suppress("UNCHECKED_CAST")
                cont.resume(task.result as T)
            } else {
                cont.resumeWithException(task.exception ?: IllegalStateException("task_failed"))
            }
        }
    }
}

/** The Play services status code of [e] or of an [ApiException] in its cause chain; null when there is none. */
internal fun apiStatusCode(e: Throwable): Int? =
    generateSequence(e) { it.cause }.take(8).filterIsInstance<ApiException>().firstOrNull()?.statusCode

/**
 * Maps a Play services auth status code to a [TokenResult] without exposing exception details (§3.1). Anything but
 * "the user must act" keeps its numeric code (`auth_N`) so the screens can show it (DEVELOPER_ERROR 10 = SHA-1 /
 * package mismatch in the Cloud Console); no code at all is `auth_error`.
 */
internal fun authExceptionResult(statusCode: Int?): TokenResult = when (statusCode) {
    null -> TokenResult.Unavailable(DriveErrors.AUTH_UNKNOWN)
    CommonStatusCodes.SIGN_IN_REQUIRED, CommonStatusCodes.RESOLUTION_REQUIRED -> TokenResult.NeedsUser(null)
    else -> TokenResult.Unavailable(DriveErrors.authReason(statusCode))
}

/**
 * Reads the consent-screen result (§3.1): the intent is parsed even for a non-OK result code so a setup error's status
 * code (e.g. DEVELOPER_ERROR 10) is shown instead of being taken for a cancel. Decision: [DriveErrors.consentFailure].
 */
internal fun consentFailureReason(context: Context, resultCode: Int, data: Intent?): String? {
    val ok = resultCode == android.app.Activity.RESULT_OK
    if (data == null) return DriveErrors.consentFailure(ok, null)
    return try {
        Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
        DriveErrors.consentFailure(ok, null)
    } catch (e: Exception) {
        val code = apiStatusCode(e)
        DriveErrors.consentFailure(ok, code, parseFailed = code == null)
    }
}
