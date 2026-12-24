package io.github.stopthinkingman.kirok.network.stt

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/** Ogg pages (RFC 3533) with Opus in them (RFC 7845). Granule positions count samples at 48 kHz. */
internal object OggOpus {
    const val RATE = 48_000
    const val HEADER = 27
    const val CONTINUED = 1
    const val BOS = 2
    const val EOS = 4
    /** 6.5 ms, the delay of libopus for 20 ms frames: for an encoder that does not name its own. */
    const val PRE_SKIP = 312
    /** Longest Opus packet: 120 ms. */
    const val MAX_PACKET = 5760

    val CAPTURE = "OggS".toByteArray()
    val HEAD = "OpusHead".toByteArray()
    val TAGS = "OpusTags".toByteArray()

    fun ByteArray.startsWith(prefix: ByteArray, at: Int = 0): Boolean =
        at >= 0 && size - at >= prefix.size && prefix.indices.all { this[at + it] == prefix[it] }

    fun le(b: ByteArray): ByteBuffer = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    /**
     * How many samples a packet holds, from its table-of-contents byte (RFC 6716 3.1) and, with several frames, the byte after
     * it; [length] is that of the whole packet. -1: not an Opus packet.
     */
    fun samples(start: ByteArray, length: Int = start.size): Int {
        if (length < 1) return -1
        val toc = start[0].toInt() and 0xFF
        val config = toc shr 3
        val frame = when {
            config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3]
            config < 16 -> intArrayOf(480, 960)[config and 1]
            else -> 120 shl (config and 3)
        }
        val count = when (toc and 3) {
            0 -> 1
            1, 2 -> 2
            else -> if (length < 2) return -1 else start[1].toInt() and 0x3F
        }
        return (frame * count).takeIf { count > 0 && it <= MAX_PACKET } ?: -1
    }

    /** [how]: 1 the delay the encoder names, 2 its OpusHead, 3 its OpusHead brought to 48 kHz, 4 its OpusHead though it is no likely delay, 0 neither was there. */
    data class PreSkip(val samples: Int, val how: Int)

    /**
     * The pre-skip for what an encoder fed at [inputRate] gives as `csd-0`: an OpusHead alone, or Android's bundle of marker,
     * length and value. RFC 7845 counts it at 48 kHz. Android's encoder writes it at its own rate (104 at 16 kHz, where the
     * sound really comes 312 late), but names the right delay in nanoseconds next to it. [asGiven] takes the OpusHead's word.
     *
     * The order holds because the app feeds 16 kHz only ([OpusFrames.RATE]): there the encoder's own number is below the likely
     * ones. At 24 kHz it would be 156 and pass for right, so for other rates an OpusHead alone is taken as it is.
     */
    fun preSkip(csd: ByteArray?, inputRate: Int, asGiven: Boolean = PRE_SKIP_AS_GIVEN): PreSkip {
        val head = csd?.let { if (it.startsWith(HEAD)) it else bundled(it, "AOPUSHDR") }?.takeIf { it.size >= 12 && it.startsWith(HEAD) }
            ?.let { le(it).getShort(10).toInt() and 0xFFFF }
        val delay = csd?.let { bundled(it, "AOPUSDLY") }?.takeIf { it.size == 8 }?.let { le(it).getLong(0) }
            ?.takeIf { it in 0..1_000_000_000 }?.let { ((it * RATE + 500_000_000) / 1_000_000_000).toInt() }
        // The first that can be the delay of an Opus encoder wins.
        val likely = if (asGiven) emptyList() else listOfNotNull(
            delay?.let { PreSkip(it, 1) },
            head?.takeIf { inputRate == 16_000 }?.let { PreSkip(it, 2) },
            head?.takeIf { inputRate == 16_000 }?.let { PreSkip(it * 3, 3) },
        )
        return likely.firstOrNull { it.samples in LIKELY_DELAY } ?: head?.let { PreSkip(it, 4) } ?: PreSkip(PRE_SKIP, 0)
    }

    /** True: write the encoder's own number (104) as v0.11.0 did, should a server ever refuse the right one. */
    private const val PRE_SKIP_AS_GIVEN = false
    /** 2.5 to 20 ms at 48 kHz. */
    private val LIKELY_DELAY = 120..960

    private fun bundled(csd: ByteArray, marker: String): ByteArray? {
        val b = le(csd)
        var at = 0
        while (csd.size - at >= 16) {
            val length = b.getLong(at + 8)
            if (length !in 0..(csd.size - at - 16)) return null
            if (csd.startsWith(marker.toByteArray(), at)) return csd.copyOfRange(at + 16, at + 16 + length.toInt())
            at += 16 + length.toInt()
        }
        return null
    }

    private val CRC = IntArray(256) { i -> (0 until 8).fold(i shl 24) { r, _ -> if (r < 0) (r shl 1) xor 0x04c11db7 else r shl 1 } }

    fun crc(b: ByteArray, size: Int = b.size, start: Int = 0): Int {
        var c = start
        for (i in 0 until size) c = (c shl 8) xor CRC[(c ushr 24) xor (b[i].toInt() and 0xFF)]
        return c
    }

    class Page(val flags: Int, val granule: Long, val serial: Int, val sequence: Int, val sound: Boolean, val lacing: ByteArray, val body: ByteArray)

    /** What follows is no page, or only a part of one. */
    val NO_PAGE = Page(0, 0, 0, 0, false, ByteArray(0), ByteArray(0))

    /** The next page; null at the end. [Page.sound]: its checksum is right. */
    fun read(input: InputStream): Page? {
        val h = input.readNBytes(HEADER)
        if (h.isEmpty()) return null
        if (h.size < HEADER || !h.startsWith(CAPTURE) || h[4] != 0.toByte()) return NO_PAGE
        val lacing = input.readNBytes(h[26].toInt() and 0xFF)
        val length = lacing.sumOf { it.toInt() and 0xFF }
        val body = input.readNBytes(length)
        if (lacing.size < (h[26].toInt() and 0xFF) || body.size < length) return NO_PAGE
        val b = le(h)
        val said = b.getInt(22)
        b.putInt(22, 0)
        return Page(h[5].toInt(), b.getLong(6), b.getInt(14), b.getInt(18), crc(body, start = crc(lacing, start = crc(h))) == said, lacing, body)
    }
}

/**
 * Writes one mono Opus stream. The positions come from the packets alone, never from the times an encoder gives them: one Android
 * encoder names the end of a packet and a later one its start, and MediaMuxer writes down either as it is (MAI refused the latter).
 */
internal class OggOpusWriter(private val out: OutputStream, private val preSkip: Int, inputRate: Int, private val serial: Int = Random.nextInt()) {
    private class Packet(val bytes: ByteArray, val samples: Int)

    /** The newest packets: how many of them are only filling is known at the end. */
    private val held = ArrayDeque<Packet>()
    private var heldSamples = 0L
    private val page = mutableListOf<Packet>()
    private var pageSamples = 0
    private var sequence = 0
    /** Samples in all packets that have left [held]. */
    private var position = 0L

    init {
        val head = ByteArray(19).also {
            OggOpus.le(it).put(OggOpus.HEAD).put(1).put(1).putShort(preSkip.toShort()).putInt(inputRate).putShort(0).put(0)
        }
        val vendor = "libopus".toByteArray()
        val tags = ByteArray(16 + vendor.size).also { OggOpus.le(it).put(OggOpus.TAGS).putInt(vendor.size).put(vendor).putInt(0) }
        write(listOf(head), 0, OggOpus.BOS)
        write(listOf(tags), 0, 0)
    }

    fun packet(bytes: ByteArray) {
        val samples = OggOpus.samples(bytes)
        require(samples > 0 && segments(bytes) <= 255) { "not an Opus packet" }
        held.addLast(Packet(bytes, samples))
        heldSamples += samples
        while (heldSamples - held.first().samples >= HOLD) release()
    }

    /** [samples] of sound at 48 kHz went in: what the packets hold beyond that is cut off by the last position. */
    fun finish(samples: Long) {
        val end = minOf(preSkip + samples, position + heldSamples)
        while (held.isNotEmpty() && position + heldSamples - held.last().samples >= end) heldSamples -= held.removeLast().samples
        while (held.isNotEmpty()) release()
        check(page.isNotEmpty()) { "no output" }
        flush(end, OggOpus.EOS)
        out.flush()
    }

    private fun release() {
        val p = held.removeFirst()
        heldSamples -= p.samples
        if (page.isNotEmpty() && (pageSamples + p.samples > PAGE || page.sumOf { segments(it.bytes) } + segments(p.bytes) > 255)) flush(position, 0)
        page += p
        pageSamples += p.samples
        position += p.samples
    }

    private fun flush(granule: Long, flags: Int) {
        write(page.map { it.bytes }, granule, flags)
        page.clear()
        pageSamples = 0
    }

    private fun segments(packet: ByteArray) = packet.size / 255 + 1

    private fun write(packets: List<ByteArray>, granule: Long, flags: Int) {
        val count = packets.sumOf(::segments)
        val bytes = ByteArray(OggOpus.HEADER + count + packets.sumOf { it.size })
        val b = OggOpus.le(bytes)
        b.put(OggOpus.CAPTURE).put(0).put(flags.toByte()).putLong(granule).putInt(serial).putInt(sequence++).putInt(0).put(count.toByte())
        // A packet ends with a segment shorter than 255, which is an empty one after a length that 255 divides.
        for (p in packets) {
            repeat(p.size / 255) { b.put(255.toByte()) }
            b.put((p.size % 255).toByte())
        }
        packets.forEach(b::put)
        b.putInt(22, OggOpus.crc(bytes))
        out.write(bytes)
    }

    companion object {
        /** A page holds up to a second. */
        const val PAGE = OggOpus.RATE
        /** More than the silence that is fed after the end, whatever the encoder adds to it. */
        const val HOLD = OggOpus.RATE / 2
    }
}
