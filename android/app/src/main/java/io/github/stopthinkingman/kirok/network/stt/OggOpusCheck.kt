package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.network.stt.OggOpus.startsWith
import java.io.InputStream

/** Reads the structure of an Ogg-Opus file page by page, before it is sent. Null: nothing wrong. Else a word for what is. */
internal object OggOpusCheck {
    /** For what the app wrote itself: everything has to be right. [samples]: how much sound went in, at 48 kHz; exactly that has to come out. */
    fun written(input: InputStream, samples: Long): String? {
        var serial = 0
        var total = 0L
        var last = 0L
        var preSkip = 0
        var n = 0
        var ended = false
        while (true) {
            val page = OggOpus.read(input) ?: break
            if (ended) return "after the end"
            if (page === OggOpus.NO_PAGE) return "page"
            if (!page.sound) return "checksum"
            if (n == 0) serial = page.serial
            if (page.serial != serial || page.sequence != n) return "sequence"
            val packets = Packets().apply { add(page) }
            if (page.flags and OggOpus.CONTINUED != 0 || packets.open || packets.done.isEmpty()) return "packets"
            if ((page.flags and OggOpus.BOS != 0) != (n == 0)) return "start"
            ended = page.flags and OggOpus.EOS != 0
            if (n < 2) {
                val header = packets.done.singleOrNull() ?: return "headers"
                if (ended || page.granule != 0L || !(if (n == 0) head(header) else tags(header))) return "headers"
                if (n == 0) preSkip = OggOpus.le(header.start).getShort(10).toInt() and 0xFFFF
            } else {
                for (p in packets.done) total += OggOpus.samples(p.start, p.length).also { if (it < 0) return "packets" }
                if (page.granule <= last || page.granule > total || page.granule != total && !ended) return if (n == 2) "first position" else "position"
                last = page.granule
            }
            n++
        }
        if (!ended) return "no end"
        // Less when the encoder gave too few packets: the writer then ends where they end.
        return if (last - preSkip != samples) "length" else null
    }

    /**
     * For a file that another app made: only what libsndfile refuses or finds no length in, which the MAI servers read files with.
     * Everything it reads over (a missing end, a gap, a later start) is let through.
     */
    fun refused(input: InputStream): String? {
        val first = OggOpus.read(input) ?: return "headers"
        val packets = Packets().apply { add(first) }
        if (!first.sound || first.flags and OggOpus.BOS == 0 || packets.done.singleOrNull()?.let(::head) != true) return "headers"
        val preSkip = OggOpus.le(packets.done.single().start).getShort(10).toInt() and 0xFFFF
        packets.done.clear()
        var tagged = false
        var last: Long? = null
        var sequence = first.sequence
        while (true) {
            val page = OggOpus.read(input)?.takeIf { it !== OggOpus.NO_PAGE } ?: break
            if (!page.sound) { if (tagged) continue else return "headers" }
            if (page.serial != first.serial) continue
            val gap = page.sequence != sequence + 1
            sequence = page.sequence
            if (gap) packets.drop()
            packets.add(page)
            if (packets.done.isEmpty()) continue
            if (!tagged) {
                if (!tags(packets.done.removeAt(0))) return "headers"
                tagged = true
                if (packets.done.isEmpty()) continue
            }
            val held = packets.done.sumOf { maxOf(OggOpus.samples(it.start, it.length), 0) }.toLong()
            packets.done.clear()
            val before = last
            val end = page.flags and OggOpus.EOS != 0
            if (before == null) {
                if (held == 0L) return "first position"
                // Not known (-1) counts as very late there. An only page that ends before the pre-skip would hold less than nothing.
                if (if (end) page.granule !in preSkip..held else page.granule in 0 until held) return "first position"
            } else if (!gap && !end && page.granule != -1L && before != -1L && page.granule - before < held) return "position"
            last = page.granule
            if (end) break
        }
        return if (last == null) "no sound" else null
    }

    /** [start]: enough of a packet to know what it is; none is kept whole. */
    private class Packet(val start: ByteArray, val length: Int)

    /** Puts packets together from the segments of pages, also over a page's end. */
    private class Packets {
        val done = mutableListOf<Packet>()
        private var start = ByteArray(0)
        private var length = 0
        var open = false
            private set
        private var skip = false

        fun drop() { start = ByteArray(0); length = 0; open = false; skip = false }

        fun add(page: OggOpus.Page) {
            // The rest of a packet whose start is not there, or a start whose rest is not.
            if (page.flags and OggOpus.CONTINUED != 0) skip = !open else drop()
            var at = 0
            for (l in page.lacing) {
                val n = l.toInt() and 0xFF
                if (!skip) {
                    if (start.size < KEEP) start += page.body.copyOfRange(at, at + minOf(n, KEEP - start.size))
                    length += n
                    open = true
                }
                at += n
                if (n < 255) {
                    if (!skip) done += Packet(start, length)
                    drop()
                }
            }
        }
    }

    private const val KEEP = 300

    private fun head(p: Packet): Boolean {
        if (p.length !in 19..276 || !p.start.startsWith(OggOpus.HEAD) || p.start[8] !in 0..1) return false
        val channels = p.start[9].toInt() and 0xFF
        return if (p.start[18] == 0.toByte()) p.length == 19 && channels in 1..2 else p.length == 21 + channels && channels > 0
    }

    private fun tags(p: Packet): Boolean =
        p.length >= 16 && p.start.startsWith(OggOpus.TAGS) && (OggOpus.le(p.start).getInt(8).toLong() and 0xFFFFFFFFL) <= p.length - 16
}
