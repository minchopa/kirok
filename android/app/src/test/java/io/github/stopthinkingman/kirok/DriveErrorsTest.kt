package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.gdrive.TokenResult
import io.github.stopthinkingman.kirok.data.gdrive.apiStatusCode
import io.github.stopthinkingman.kirok.data.gdrive.authExceptionResult
import io.github.stopthinkingman.kirok.network.gdrive.DriveAuthIssue
import io.github.stopthinkingman.kirok.network.gdrive.DriveErrors
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drive auth error classification (GDRIVE_BACKUP_PLAN §3.1): setup errors keep their status code on screen. */
class DriveErrorsTest {
    @Test
    fun classifyAuthTable() {
        val cases = listOf(
            "no_gms" to DriveAuthIssue.NoPlayServices,
            "auth_10" to DriveAuthIssue.Config(10),
            "auth_7" to DriveAuthIssue.Network(7),
            "auth_15" to DriveAuthIssue.Network(15),
            "auth_16" to DriveAuthIssue.Canceled(16),
            "auth_8" to DriveAuthIssue.Other(8),
            "auth_17" to DriveAuthIssue.Other(17),
            "auth_error" to DriveAuthIssue.Unknown,
            "auth_" to DriveAuthIssue.Unknown,
            "garbage" to DriveAuthIssue.Unknown,
            "" to DriveAuthIssue.Unknown,
        )
        for ((reason, want) in cases) assertEquals(reason, want, DriveErrors.classifyAuth(reason))
    }

    @Test
    fun messagesShowTheStatusCodeAndNotPlayServicesMissing() {
        assertEquals("Google Drive 인증 설정 오류 (코드 10)", DriveErrors.connectMessageKo("auth_10"))
        assertEquals("Google Drive 인증 오류 (코드 8)", DriveErrors.connectMessageKo("auth_8"))
        assertTrue(DriveErrors.connectMessageKo("auth_7").endsWith("(코드 7)"))
        assertEquals("Google Drive 인증 오류", DriveErrors.connectMessageKo("auth_error"))
        assertTrue(DriveErrors.connectMessageKo("no_gms").contains("Play 서비스가 없어"))
        for (r in listOf("auth_10", "auth_8", "auth_7", "auth_error", "x")) {
            assertFalse(r, DriveErrors.connectMessageKo(r).contains("Play 서비스"))
        }
        assertEquals("Google Drive 인증 설정 오류 (코드 10)", DriveErrors.messageKo(DriveException.Unavailable("auth_10")))
    }

    @Test
    fun apiExceptionStatusCodesMapToTokenResults() {
        assertEquals(TokenResult.Unavailable("auth_10"), authExceptionResult(10))
        assertEquals(TokenResult.Unavailable("auth_8"), authExceptionResult(8))
        assertEquals(TokenResult.Unavailable("auth_error"), authExceptionResult(null))
        assertTrue(authExceptionResult(4) is TokenResult.NeedsUser) // SIGN_IN_REQUIRED
        assertTrue(authExceptionResult(6) is TokenResult.NeedsUser) // RESOLUTION_REQUIRED
        assertEquals("auth_10", DriveErrors.authReason(10))
        assertNull(apiStatusCode(IllegalStateException("x", RuntimeException("y"))))
    }

    @Test
    fun consentResultTable() {
        // (resultOk, statusCode, parseFailed) → reason (null = success)
        assertNull(DriveErrors.consentFailure(true, null))
        assertEquals("auth_16", DriveErrors.consentFailure(false, null)) // plain cancel
        assertEquals("auth_10", DriveErrors.consentFailure(false, 10)) // setup error with a non-OK result code
        assertEquals("auth_10", DriveErrors.consentFailure(true, 10))
        assertEquals("auth_16", DriveErrors.consentFailure(false, 16))
        assertEquals("auth_error", DriveErrors.consentFailure(true, null, parseFailed = true))
        assertEquals("auth_16", DriveErrors.consentFailure(false, null, parseFailed = true))
        assertTrue(DriveErrors.classifyAuth(DriveErrors.consentFailure(false, null)!!) is DriveAuthIssue.Canceled)
        assertTrue(DriveErrors.classifyAuth(DriveErrors.consentFailure(false, 10)!!) is DriveAuthIssue.Config)
    }
}
