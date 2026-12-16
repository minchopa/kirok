package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.imports.ImportBatch
import io.github.stopthinkingman.kirok.data.imports.ImportItem
import io.github.stopthinkingman.kirok.data.imports.ImportRules
import io.github.stopthinkingman.kirok.data.imports.ImportRules.Reject
import io.github.stopthinkingman.kirok.ui.share.ShareRules
import io.github.stopthinkingman.kirok.util.Hashing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** §6.11 / §9.2 — exported share entry point and multi-file import. */
class ShareImportTest {
    private val pkg = "io.github.stopthinkingman.kirok"

    @Test fun onlyForeignContentUrisAreAccepted() {
        assertNull(ImportRules.checkUri("content", "com.kakao.talk.FileProvider", pkg))
        assertNull(ImportRules.checkUri("content", "media", pkg))
        assertEquals(Reject.SCHEME, ImportRules.checkUri("file", null, pkg))
        assertEquals(Reject.SCHEME, ImportRules.checkUri("FILE", "", pkg))
        assertEquals(Reject.SCHEME, ImportRules.checkUri("http", "evil.example", pkg))
        assertEquals(Reject.SCHEME, ImportRules.checkUri("content", null, pkg))
        // confused deputy: our own FileProvider (would let another app make us upload private files)
        assertEquals(Reject.OWN_PROVIDER, ImportRules.checkUri("content", "$pkg.files", pkg))
        assertEquals(Reject.OWN_PROVIDER, ImportRules.checkUri("content", "$pkg.androidx-startup", pkg))
        // userId@authority resolves to the same provider
        assertEquals(Reject.OWN_PROVIDER, ImportRules.checkUri("content", "0@$pkg.files", pkg))
        assertEquals(Reject.OWN_PROVIDER, ImportRules.checkUri("content", "10@${pkg.uppercase()}.FILES", pkg))
        assertNull(ImportRules.checkUri("content", "0@media", pkg))
        assertEquals(Reject.SCHEME, ImportRules.checkUri("content", "0@", pkg))
    }

    @Test fun mimeAllowList() {
        assertTrue(ImportRules.mimeAllowed("audio/mp4"))
        assertTrue(ImportRules.mimeAllowed("Audio/AMR; codecs=x"))
        assertTrue(ImportRules.mimeAllowed("application/ogg"))
        assertFalse(ImportRules.mimeAllowed("*/*"))
        assertFalse(ImportRules.mimeAllowed("image/jpeg"))
        assertFalse(ImportRules.mimeAllowed("application/pdf"))
        assertFalse(ImportRules.mimeAllowed(null))
        // providers that only say octet-stream: decided by extension, then by actually reading a duration
        assertTrue(ImportRules.accepts("application/octet-stream", "회의.m4a"))
        assertTrue(ImportRules.accepts(null, "x.opus"))
        assertFalse(ImportRules.accepts("application/octet-stream", "payload.apk"))
        assertFalse(ImportRules.accepts("text/html", "x.m4a"))
    }

    @Test fun namesNeverBecomePaths() {
        assertEquals("passwd", ImportRules.displayName("../../etc/passwd"))
        assertEquals("a.m4a", ImportRules.displayName("..\\..\\a.m4a"))
        assertEquals("공유된 오디오", ImportRules.displayName(null))
        assertEquals("공유된 오디오", ImportRules.displayName("../.."))
        assertEquals("ab.m4a", ImportRules.displayName("a\u0000\u0007b.m4a"))
        assertEquals("evilgpj.m4a", ImportRules.displayName("evil‮gpj.m4a")) // RTL override removed
        assertEquals(ImportRules.MAX_NAME, ImportRules.displayName("가".repeat(300)).length)
        // stored name = uuid + allow-listed extension only
        assertEquals("m4a", ImportRules.extension("x.M4A", null))
        assertEquals("mp3", ImportRules.extension("noext", "audio/mpeg"))
        assertEquals("m4a", ImportRules.extension("x.sh", "application/x-sh"))
        assertEquals("0f8fad5b-d9cb-469f-a165-70867728950e.ogg", ImportRules.storedName("0f8fad5b-d9cb-469f-a165-70867728950e", "ogg"))
        listOf("../x" to "m4a", "abcdefgh" to "sh", "abc/../def" to "m4a").forEach { (u, e) ->
            try { ImportRules.storedName(u, e); fail("$u.$e accepted") } catch (_: IllegalArgumentException) {}
        }
    }

    @Test fun copyHashesAndEnforcesLimitsWhileStreaming() {
        val data = ByteArray(300_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val r = ImportRules.copy(ByteArrayInputStream(data), out)
        assertEquals(data.size.toLong(), r.bytes)
        assertEquals(Hashing.sha256Hex(ByteArrayInputStream(data)), r.sha256)
        assertEquals(data.toList(), out.toByteArray().toList())
        // size header is not trusted: an endless stream is cut at the limit
        val endless = object : InputStream() { override fun read() = 1; override fun read(b: ByteArray, off: Int, len: Int) = len }
        try { ImportRules.copy(endless, ByteArrayOutputStream(), maxBytes = 1_000_000); fail() } catch (e: ImportRules.CopyFailed) { assertEquals(Reject.TOO_LARGE, e.reason) }
        // free space checked before and during the copy
        try { ImportRules.copy(ByteArrayInputStream(data), ByteArrayOutputStream(), freeBytes = { 10 }); fail() } catch (e: ImportRules.CopyFailed) { assertEquals(Reject.NO_SPACE, e.reason) }
        var free = ImportRules.MIN_FREE_BYTES + 1
        val big = object : InputStream() {
            var left = 20L * 1024 * 1024
            override fun read() = error("unused")
            override fun read(b: ByteArray, off: Int, len: Int): Int { if (left <= 0) return -1; val n = minOf(len.toLong(), left).toInt(); left -= n; free -= n; return n }
        }
        try { ImportRules.copy(big, java.io.OutputStream.nullOutputStream(), freeBytes = { free }); fail() } catch (e: ImportRules.CopyFailed) { assertEquals(Reject.NO_SPACE, e.reason) }
    }

    @Test fun orphanCopiesAreFoundButFreshSharesKept() {
        val now = 10 * ImportRules.ORPHAN_AGE_MS
        val files = listOf("a.m4a" to 0L, "b.m4a" to 0L, "c.m4a" to now - 1000)
        assertEquals(listOf("b.m4a"), ImportRules.orphans(files, setOf("a.m4a"), now))
        assertEquals("a.m4a", ImportRules.importedName("file:///data/user/0/io.github.stopthinkingman.kirok/files/imports/a.m4a"))
        assertNull(ImportRules.importedName("file:///data/user/0/io.github.stopthinkingman.kirok/files/attachments/a.jpg"))
        assertNull(ImportRules.importedName("content://media/external/audio/media/5"))
    }

    @Test fun confirmationTotalsCountOnlyWhatWillBeTranscribed() {
        fun item(ms: Long, existing: Long? = null, deleted: Boolean = false) =
            ImportItem("file:///x/imports/$ms.m4a", "n", "audio/mp4", 1, ms, "s$ms", true, existing, deleted)
        val b = ImportBatch(listOf(item(60_000), item(120_000, existing = 3), item(30_000, existing = 4, deleted = true)), emptyList())
        assertEquals(90_000, b.totalMs)
        assertEquals(1, b.newItems.size)
    }
    @Test fun shareEntryGateAndCleanupSelection() {
        assertTrue(ShareRules.needsOnboarding(onboardingDone = false, consentGiven = true))
        assertTrue(ShareRules.needsOnboarding(onboardingDone = true, consentGiven = false))
        assertFalse(ShareRules.needsOnboarding(onboardingDone = true, consentGiven = true))

        fun item(id: Long, existing: Long? = null, deleted: Boolean = false) =
            ImportItem("file:///x/imports/$id.m4a", "n$id", "audio/mp4", 1, 1000, null, true, existing, deleted)
        val fresh = item(1)
        val liveDup = item(2, existing = 20)
        val deletedDup = item(3, existing = 30, deleted = true)
        val items = listOf(fresh, liveDup, deletedDup)
        assertEquals(listOf(fresh, deletedDup), ShareRules.chosen(items, queue = true))
        assertEquals(listOf(fresh), ShareRules.chosen(items, queue = false))
        val leftovers = ShareRules.leftovers(items, ShareRules.chosen(items, queue = true))
        assertEquals(listOf(liveDup), leftovers.items)
        assertTrue(ShareRules.leftovers(items, ShareRules.chosen(items, queue = false)).items.containsAll(listOf(liveDup, deletedDup)))
    }

}
