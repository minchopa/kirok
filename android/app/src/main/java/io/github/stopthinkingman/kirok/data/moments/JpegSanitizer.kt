package io.github.stopthinkingman.kirok.data.moments

import java.io.ByteArrayOutputStream

/**
 * Removes every metadata segment from a JPEG (V3_PLAUD_PLAN.md §6.3, §9.7): APP1..APP15 (EXIF incl. GPS, XMP, ICC,
 * maker notes) and COM. Only APP0 (JFIF) and the image segments are kept. Pure, so it is unit-tested; applied after
 * re-encoding as a second barrier. Returns null for input that is not a well-formed JPEG.
 */
object JpegSanitizer {
    private const val SOI = 0xD8
    private const val SOS = 0xDA
    private const val EOI = 0xD9

    fun strip(src: ByteArray): ByteArray? {
        if (src.size < 4 || u(src[0]) != 0xFF || u(src[1]) != SOI) return null
        val out = ByteArrayOutputStream(src.size)
        out.write(0xFF); out.write(SOI)
        var i = 2
        while (i < src.size) {
            if (u(src[i]) != 0xFF) return null
            var marker = u(src[i + 1])
            // fill bytes
            while (marker == 0xFF && i + 2 < src.size) { i++; marker = u(src[i + 1]) }
            if (marker == EOI) { out.write(0xFF); out.write(EOI); return out.toByteArray() }
            if (marker in 0xD0..0xD7 || marker == 0x01) { out.write(0xFF); out.write(marker); i += 2; continue }
            if (i + 3 >= src.size) return null
            val len = (u(src[i + 2]) shl 8) or u(src[i + 3])
            if (len < 2 || i + 2 + len > src.size) return null
            val drop = marker in 0xE1..0xEF || marker == 0xFE
            if (!drop) out.write(src, i, 2 + len)
            i += 2 + len
            if (marker == SOS) {
                // entropy-coded data up to EOI: copied as is
                out.write(src, i, src.size - i)
                return out.toByteArray()
            }
        }
        return out.toByteArray()
    }

    /** True when any metadata segment (APP1..APP15 / COM) is present before the scan. */
    fun hasMetadata(src: ByteArray): Boolean {
        if (src.size < 4 || u(src[0]) != 0xFF || u(src[1]) != SOI) return false
        var i = 2
        while (i + 3 < src.size && u(src[i]) == 0xFF) {
            val marker = u(src[i + 1])
            if (marker == SOS || marker == EOI) return false
            if (marker in 0xE1..0xEF || marker == 0xFE) return true
            val len = (u(src[i + 2]) shl 8) or u(src[i + 3])
            if (len < 2) return false
            i += 2 + len
        }
        return false
    }

    private fun u(b: Byte) = b.toInt() and 0xFF
}
