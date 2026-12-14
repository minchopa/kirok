package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.moments.JpegSanitizer
import io.github.stopthinkingman.kirok.data.moments.PhotoStore
import io.github.stopthinkingman.kirok.data.templates.TemplateRules
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoAndTemplateTest {
    private fun seg(marker: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte()) + payload
    }

    private val jfif = seg(0xE0, "JFIF\u0000\u0001\u0001".toByteArray())
    private val exif = seg(0xE1, "Exif\u0000\u0000GPS 37.5665N 126.9780E".toByteArray())
    private val xmp = seg(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<x:gps/>".toByteArray())
    private val comment = seg(0xFE, "taken at home".toByteArray())
    private val dqt = seg(0xDB, ByteArray(65) { 1 })
    private val sos = seg(0xDA, byteArrayOf(1, 1, 0, 0, 63, 0))
    private val scan = byteArrayOf(0x12, 0x34, 0xFF.toByte(), 0x00, 0x56, 0xFF.toByte(), 0xD9.toByte())
    private val soi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())

    @Test fun exifGpsXmpAndCommentsAreRemoved() {
        val src = soi + jfif + exif + xmp + comment + dqt + sos + scan
        assertTrue(JpegSanitizer.hasMetadata(src))
        val out = JpegSanitizer.strip(src)!!
        assertFalse(JpegSanitizer.hasMetadata(out))
        assertFalse(String(out, Charsets.ISO_8859_1).contains("GPS"))
        assertFalse(String(out, Charsets.ISO_8859_1).contains("home"))
        // image data untouched
        assertArrayEquals(soi + jfif + dqt + sos + scan, out)
    }

    @Test fun cleanJpegIsUnchangedAndGarbageRejected() {
        val clean = soi + jfif + dqt + sos + scan
        assertArrayEquals(clean, JpegSanitizer.strip(clean))
        assertNull(JpegSanitizer.strip("not a jpeg".toByteArray()))
        assertNull(JpegSanitizer.strip(soi + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0x7F, 0x00))) // truncated segment
    }

    @Test fun photoScaleAndFolders() {
        assertEquals(2048 to 1536, PhotoStore.scale(4032, 3024))
        assertEquals(1536 to 2048, PhotoStore.scale(3024, 4032))
        assertEquals(800 to 600, PhotoStore.scale(800, 600))
        assertEquals("12", PhotoStore.dirName(12, null))
        assertEquals("s-3", PhotoStore.dirName(null, 3))
    }

    @Test fun templateValidation() {
        assertTrue(TemplateRules.errors("주간보고", "형식으로 정리", listOf("한 일"), "ko").isEmpty())
        assertFalse(TemplateRules.errors("", "x", emptyList(), "").isEmpty())
        assertFalse(TemplateRules.errors("a".repeat(41), "x", emptyList(), "").isEmpty())
        assertFalse(TemplateRules.errors("a", "x".repeat(2001), emptyList(), "").isEmpty())
        assertFalse(TemplateRules.errors("a", "x", (1..9).map { "s$it" }, "").isEmpty())
        assertFalse(TemplateRules.errors("a", "x", listOf("s".repeat(31)), "").isEmpty())
        assertFalse(TemplateRules.errors("a", "x", emptyList(), "klingon").isEmpty())
    }

    @Test fun templateShareRoundTrip() {
        val t = TemplateRules.build(null, " 주간보고 ", "notes", "형식", listOf("한 일", " ", "한 일", "이슈"), "en", false, 5)
        assertEquals("주간보고", t.name)
        assertEquals(listOf("한 일", "이슈"), TemplateRules.sections(t))
        val text = TemplateRules.export(t)
        val back = TemplateRules.import(text)
        assertNotNull(back)
        assertEquals("주간보고", back!!.name)
        assertEquals(listOf("한 일", "이슈"), back.sections)
        assertEquals("en", back.language)
        assertNull(TemplateRules.import("""{"type":"other","name":"x","instructions":"y"}"""))
        assertNull(TemplateRules.import("""{"type":"kirok-template","name":"","instructions":"y"}"""))
        assertNull(TemplateRules.import("garbage"))
        assertEquals(SummaryTemplateEntity.MAX_SECTIONS, 8)
    }
}
