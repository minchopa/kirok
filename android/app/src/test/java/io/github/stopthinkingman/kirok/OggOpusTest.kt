package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.OggOpus
import io.github.stopthinkingman.kirok.network.stt.OggOpusCheck
import io.github.stopthinkingman.kirok.network.stt.OggOpusWriter
import io.github.stopthinkingman.kirok.network.stt.OpusFrames
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** The Ogg-Opus file for MAI: how it is written, and what the check before sending finds in a broken one. */
class OggOpusTest {
    /** One page of a file, to look at and to break. */
    private class P(val bytes: ByteArray) {
        private val b = OggOpus.le(bytes)
        var flags: Int get() = bytes[5].toInt(); set(v) { bytes[5] = v.toByte() }
        var granule: Long get() = b.getLong(6); set(v) { b.putLong(6, v) }
        var serial: Int get() = b.getInt(14); set(v) { b.putInt(14, v) }
        var sequence: Int get() = b.getInt(18); set(v) { b.putInt(18, v) }
        val lacing get() = bytes.copyOfRange(27, 27 + (bytes[26].toInt() and 0xFF)).map { it.toInt() and 0xFF }
        val body get() = bytes.copyOfRange(27 + lacing.size, bytes.size)
        fun sealed() = apply { b.putInt(22, 0); b.putInt(22, OggOpus.crc(bytes)) }
        fun copy() = P(bytes.copyOf())
    }

    private fun pages(file: ByteArray): List<P> = buildList {
        var at = 0
        while (at < file.size) {
            val n = file[at + 26].toInt() and 0xFF
            val end = at + 27 + n + (0 until n).sumOf { file[at + 27 + it].toInt() and 0xFF }
            add(P(file.copyOfRange(at, end)))
            at = end
        }
    }

    private fun List<P>.file() = ByteArrayOutputStream().also { o -> forEach { o.write(it.bytes) } }.toByteArray()
    private fun page(body: ByteArray, flags: Int, granule: Long, serial: Int, sequence: Int, lacing: List<Int> = List(body.size / 255) { 255 } + body.size % 255) =
        P(OggOpus.le(ByteArray(27 + lacing.size + body.size)).put("OggS".toByteArray()).put(0).put(flags.toByte()).putLong(granule).putInt(serial).putInt(sequence)
            .putInt(0).put(lacing.size.toByte()).apply { lacing.forEach { put(it.toByte()) } }.put(body).array()).sealed()

    /** SILK, 16 kHz, 20 ms, one frame: what the app's encoder makes. */
    private fun packet(size: Int = 60, toc: Int = 0x48, second: Int = 0) = ByteArray(size) { if (it == 0) toc.toByte() else if (it == 1) second.toByte() else it.toByte() }
    private fun written(samples: Long, packets: List<ByteArray>, preSkip: Int = 312): ByteArray =
        ByteArrayOutputStream().also { o -> OggOpusWriter(o, preSkip, 16_000, 7).apply { packets.forEach(::packet) }.finish(samples) }.toByteArray()
    /** As many packets as the app has the encoder make for [samples] of sound: the last frame filled up and 80 ms of silence. */
    private fun file(samples: Long, size: Int = 60) = written(samples, List(((samples + 959) / 960 + 4).toInt()) { packet(size) })
    private fun check(file: ByteArray, samples: Long) = OggOpusCheck.written(file.inputStream(), samples)
    private fun refused(file: ByteArray) = OggOpusCheck.refused(file.inputStream())
    /** What a decoder gives back: all samples up to the last position, without the pre-skip. */
    private fun decoded(file: ByteArray): Long = pages(file).let { it.last().granule - (OggOpus.le(it[0].body).getShort(10).toInt() and 0xFFFF) }

    @Test fun checksumOfTheStandard() {
        // CRC-32/MPEG-2 without the start value (polynomial 04c11db7, not reflected, 0, no final xor): "123456789" gives 89a1897f.
        assertEquals(0x89a1897f.toInt(), OggOpus.crc("123456789".toByteArray()))
        assertEquals(0, OggOpus.crc(ByteArray(0)))
        // The first page that Android's MediaMuxer wrote in a file that MAI read.
        val head = "4f676753000200000000000000005c7e5a4100000000" + "00000000" + "0113" + "4f7075734865616401016800803e0000000000"
        val b = head.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(47, b.size)
        assertEquals(REAL_CRC, OggOpus.crc(b))
    }

    @Test fun headers() {
        val p = pages(file(48_000))
        assertArrayEquals("OpusHead".toByteArray() + byteArrayOf(1, 1, 0x38, 1, 0x80.toByte(), 0x3e, 0, 0, 0, 0, 0), p[0].body)
        assertArrayEquals("OpusTags".toByteArray() + byteArrayOf(7, 0, 0, 0) + "libopus".toByteArray() + ByteArray(4), p[1].body)
        assertEquals(listOf(OggOpus.BOS, 0), p.take(2).map { it.flags })
        assertEquals(listOf(0L, 0L), p.take(2).map { it.granule })
        assertEquals(p.indices.toList(), p.map { it.sequence })
        assertEquals(setOf(7), p.map { it.serial }.toSet())
        for (x in p) assertArrayEquals(x.bytes, x.copy().sealed().bytes)
        assertEquals("only the last", List(p.size - 1) { false } + true, p.map { it.flags and OggOpus.EOS != 0 })
    }

    @Test fun positionsAreTheSamplesOfThePackets() {
        val p = pages(file(48_000L * 3)).drop(2)
        assertEquals("a second in each", listOf(50, 50, 50, 1), p.map { it.lacing.size })
        assertEquals(listOf(48_000L, 96_000L, 144_000L, 144_312L), p.map { it.granule })
        // The shape that MAI refused: the first position smaller than the samples before it.
        assertTrue(p[0].granule >= 960)
    }

    @Test fun theLengthIsExactToTheSample() {
        for (n in listOf(1L, 2, 159, 160, 319, 320, 321, 536, 537, 640, 641, 7_999, 15_999, 16_000, 16_001, 16_000 * 61 + 7).map { it * 3 }) for (skip in listOf(104, 120, 312, 960, 3840)) {
            val f = written(n, List(((n + 959) / 960 + 4).toInt()) { packet() }, skip)
            assertEquals("$n $skip", n, decoded(f))
            assertNull("$n $skip", check(f, n))
            assertNull("$n $skip", refused(f))
            // No packet that is only filling, and no sound that is not covered by one.
            val held = pages(f).drop(2).sumOf { it.lacing.size } * 960L
            assertTrue("$n $skip", held >= n + skip && held - 960 < n + skip)
        }
    }

    @Test fun whatAnEncoderAddsAtTheEndChangesNothing() {
        val n = 16_123L * 3
        val need = ((n + 959) / 960 + 4).toInt()
        val a = written(n, List(need) { packet() })
        assertArrayEquals("one more packet of silence, as before Android 16 QPR2", a, written(n, List(need + 1) { packet() }))
        assertArrayEquals(a, written(n, List(need + 12) { packet() }))
        // An encoder that lost sound is not papered over.
        val lost = written(n, List(need - 10) { packet() })
        assertEquals("length", check(lost, n))
    }

    /** The writer ends where the packets end when the encoder gave too few of them: that is never taken for the whole sound. */
    @Test fun aSampleLessIsFound() {
        fun needed(n: Long) = ((n + 312 + 959) / 960).toInt()
        // Sound at 16 kHz, so three to a sample: one sample more than four packets hold, a little under one percent, and 90 minutes.
        for ((n, short) in listOf(4 * 960L - 312 + 3 to 3L, 48_000L * 3 to 312L, 48_000L * 60 * 90 to 312L)) {
            val whole = List(needed(n)) { packet(3) }
            assertNull("$n", check(written(n, whole), n))
            val f = written(n, whole.drop(1))
            assertEquals("$n", n - short, decoded(f))
            assertEquals("$n", "length", check(f, n))
        }
    }

    /** Android's encoders give the same packets with other times. MediaMuxer believed the times; what the app writes does not know them. */
    @Test fun theTimesOfTheEncoderDoNotMatter() {
        val n = 16_000L * 3
        val packets = List(n.toInt() / 960 + 4) { packet(40 + it % 50) }
        // Up to Android 16 QPR1: the end of each packet, and one more at the end. Since QPR2: its start.
        val before = (packets + packet(30)).mapIndexed { i, p -> (i + 1) * 20_000L to p }
        val since = packets.mapIndexed { i, p -> i * 20_000L to p }
        fun muxer(o: List<Pair<Long, ByteArray>>) = (pages(good).take(2).map { it.copy() } + o.mapIndexed { i, (us, p) -> page(p, 0, us * 48 / 1000, 7, i + 2) }).file()
        assertNull(refused(muxer(before)))
        assertEquals("first position", refused(muxer(since)))
        val a = written(n, before.map { it.second })
        val b = written(n, since.map { it.second })
        assertArrayEquals(a, b)
        assertEquals(n, decoded(b))
        assertNull(check(b, n))
    }

    @Test fun packetsOfEveryLength() {
        val sizes = listOf(1, 2, 254, 255, 256, 509, 510, 511, 765, 1275, 4000)
        val p = sizes.map { packet(it) } + List(5) { packet(3) }
        val n = sizes.size * 960L
        val f = written(n, p)
        assertNull(check(f, n))
        val back = pages(f).drop(2).flatMap { page ->
            var at = 0
            var from = 0
            buildList { for (l in page.lacing) { at += l; if (l < 255) { add(page.body.copyOfRange(from, at)); from = at } } }
        }
        sizes.forEachIndexed { i, s -> assertArrayEquals("$s", packet(s), back[i]) }
        assertEquals(listOf(255, 0), pages(written(960, List(5) { packet(255) }))[2].lacing.take(2))
        assertEquals(listOf(255, 255, 0), pages(written(960, List(5) { packet(510) }))[2].lacing.take(3))
        assertEquals("too many segments for a page", IllegalArgumentException::class.java, runCatching { written(960, listOf(packet(255 * 255))) }.exceptionOrNull()?.javaClass)
    }

    @Test fun aPageIsFullAt255Segments() {
        for (size in listOf(1275, 1500, 4000)) {
            val n = 100 * 960L
            val f = written(n, List(105) { packet(size) })
            val p = pages(f).drop(2)
            assertTrue("$size", p.all { it.lacing.size <= 255 } && p.maxOf { it.lacing.size } > 255 - (size / 255 + 1))
            assertNull("$size", check(f, n))
            assertNull("$size", refused(f))
        }
    }

    @Test fun samplesOfAPacket() {
        val frames = listOf(480, 960, 1920, 2880)
        for (config in 0..31) {
            val one = when { config < 12 -> frames[config % 4]; config < 16 -> frames[config % 2]; else -> listOf(120, 240, 480, 960)[config % 4] }
            assertEquals("$config", one, OggOpus.samples(packet(9, config shl 3)))
            assertEquals("$config", one, OggOpus.samples(packet(9, (config shl 3) or 4)))
            for (code in 1..2) assertEquals("$config", if (one * 2 <= 5760) one * 2 else -1, OggOpus.samples(packet(9, (config shl 3) or code)))
            for (m in listOf(0, 1, 3, 6, 48, 63)) for (bits in listOf(0, 0x80, 0xC0)) {
                val all = one * m
                assertEquals("$config $m", if (m > 0 && all <= 5760) all else -1, OggOpus.samples(packet(9, (config shl 3) or 3, m or bits)))
            }
        }
        assertEquals(-1, OggOpus.samples(ByteArray(0)))
        assertEquals(-1, OggOpus.samples(byteArrayOf(0x4B)))
        // Other lengths than 20 ms, mixed in one file: 10, 40, 60, 120 ms.
        val mixed = listOf(packet(9, 0x40), packet(9, 0x50), packet(9, 0x58), packet(9, 0x58 or 1), packet(9, 0x48))
        val n = 480L + 1920 + 2880 + 5760 - 312
        val f = written(n, mixed)
        assertEquals(n, decoded(f))
        assertNull(check(f, n))
        assertNull(refused(f))
        val long = written(48_000 * 5L, List(43) { packet(9, 0x58 or 1) })
        assertTrue(pages(long).drop(2).dropLast(1).all { it.granule % 5760 == 0L })
        assertNull(check(long, 48_000 * 5L))
        assertNotNull("no packet", runCatching { written(960, listOf(ByteArray(0))) }.exceptionOrNull())
        assertNotNull("no packet at all", runCatching { written(960, emptyList()) }.exceptionOrNull())
    }

    private fun head(preSkip: Int) = "OpusHead".toByteArray() + byteArrayOf(1, 1, preSkip.toByte(), (preSkip shr 8).toByte(), 0x80.toByte(), 0x3e, 0, 0, 0, 0, 0)
    private fun part(marker: String, value: ByteArray) = marker.toByteArray() + OggOpus.le(ByteArray(8)).putLong(value.size.toLong()).array() + value
    private fun ns(v: Long) = OggOpus.le(ByteArray(8)).putLong(v).array()
    private fun bundle(preSkip: Int, delay: Long) = part("AOPUSHDR", head(preSkip)) + part("AOPUSDLY", ns(delay)) + part("AOPUSPRL", ns(80_000_000))
    private fun skip(csd: ByteArray?, rate: Int = 16_000, asGiven: Boolean = false) = OggOpus.preSkip(csd, rate, asGiven).let { it.samples to it.how }

    @Test fun preSkip() {
        // What the tablet (Android 14) and Android 16 QPR2 give, byte for byte.
        val real = ("414f50555348445213000000000000004f7075734865616401016800803e0000000000414f505553444c590800000000000000a02e630000000000" +
            "414f50555350524c080000000000000000b4c40400000000").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(real, bundle(104, 6_500_000))
        assertEquals("the delay it names", 312 to 1, skip(real))
        assertEquals("rounded", 312 to 1, skip(bundle(104, 6_499_999)))
        assertEquals(120 to 1, skip(bundle(104, 2_500_000)))
        assertEquals(960 to 1, skip(bundle(104, 20_000_000)))
        for (odd in listOf(0L, -1L, 2_400_000L, 20_100_000L, 104L, Long.MAX_VALUE, Long.MIN_VALUE)) assertEquals("$odd", 312 to 3, skip(bundle(104, odd)))
        assertEquals("OpusHead alone, at the encoder's rate", 312 to 3, skip(head(104)))
        assertEquals("OpusHead alone, right already: not 936", 312 to 2, skip(head(312)))
        assertEquals(312 to 2, skip(bundle(312, 0)))
        assertEquals("nothing likely: as it is", 3840 to 4, skip(head(3840)))
        assertEquals(0 to 4, skip(head(0)))
        assertEquals(20 to 4, skip(bundle(20, 0)))
        // The app feeds 16 kHz only. For any other rate the number alone does not tell what it counts.
        assertEquals(16_000, OpusFrames.RATE)
        assertEquals(312 to 4, skip(head(312), 48_000))
        assertEquals(104 to 4, skip(head(104), 48_000))
        assertEquals(156 to 4, skip(head(156), 24_000))
        assertEquals(312 to 1, skip(bundle(156, 6_500_000), 24_000))
        // As the app calls it: whoever turns PRE_SKIP_AS_GIVEN over has to mean it.
        assertEquals(OggOpus.PreSkip(312, 1), OggOpus.preSkip(real, OpusFrames.RATE))
        assertEquals(OggOpus.PreSkip(312, 3), OggOpus.preSkip(head(104), OpusFrames.RATE))
        assertEquals("the way back", 104 to 4, skip(real, asGiven = true))
        assertEquals(104 to 4, skip(head(104), asGiven = true))
        for (none in listOf(null, ByteArray(0), "OpusHe".toByteArray(), ByteArray(200), ByteArray(200) { -1 }, real.copyOf(20), part("AOPUSHDR", ByteArray(19))))
            assertEquals("libopus' own", 312 to 0, skip(none))
        assertEquals("cut behind the OpusHead", 312 to 3, skip(real.copyOf(50)))
    }

    private val good = file(48_000L * 5 + 300)
    private val sound = 48_000L * 5 + 300
    /** [good] with one thing changed and the checksums right again. */
    private fun broken(change: (MutableList<P>) -> Unit) = pages(good).map { it.copy() }.toMutableList().also(change).onEach { it.sealed() }.file()

    @Test fun whatTheEncoderOfAndroid16MadeOfItIsFound() {
        // Every position is the start of its packet, one packet to a page, no end: v0.11.0 on such a phone.
        fun old(first: Long) = (pages(good).take(2).map { it.copy() } + List(100) { page(packet(), 0, first + it * 960L, 7, it + 2) }).file()
        assertEquals("first position", check(old(0), 96_000 - 312))
        assertEquals("first position", refused(old(0)))
        // And where the end of the packet was named, the server took it.
        assertNull(refused(old(960)))
        assertEquals("no end", check(old(960), 96_000 - 312))
    }

    @Test fun everyKindOfDamageIsFound() {
        assertNull(check(good, sound))
        assertNull(refused(good))
        val cases = mapOf<String, Pair<String?, (MutableList<P>) -> Unit>>(
            "first position" to ("first position" to { it[2].granule = 0 }),
            "first position, one short" to ("first position" to { it[2].granule -= 1 }),
            "a later position ahead, so the next is behind" to ("position" to { it[3].granule += 960 }),
            "a later position behind" to ("position" to { it[3].granule -= 960 }),
            "a position that goes back" to ("position" to { it[4].granule = 48_000 }),
            "no end, though the last position cuts" to ("position" to { it.last().flags = 0 }),
            "end too early" to (null to { it[3].flags = OggOpus.EOS }),
            "a second start" to (null to { it[3].flags = OggOpus.BOS }),
            "no start" to ("headers" to { it[0].flags = 0 }),
            "no OpusHead" to ("headers" to { it.removeAt(0) }),
            "no OpusTags" to ("headers" to { it.removeAt(1) }),
            "a page missing" to (null to { it.removeAt(3) }),
            "pages swapped" to (null to { it.add(3, it.removeAt(4)) }),
            "a page twice" to (null to { it.add(4, it[3].copy()) }),
            "other stream inside" to (null to { it[3].serial = 8 }),
            "only headers" to ("no sound" to { p -> while (p.size > 2) p.removeAt(2) }),
            "OpusHead longer" to ("headers" to { it[0] = page(it[0].body + 0, OggOpus.BOS, 0, 7, 0) }),
            "OpusHead bundled" to ("headers" to { it[0] = page(bundle(312, 6_500_000), OggOpus.BOS, 0, 7, 0) }),
            "OpusHead without channels" to ("headers" to { it[0].bytes[28 + 9] = 0 }),
            "OpusTags with a wrong length" to ("headers" to { it[1].bytes[28 + 8] = 99 }),
            "an empty packet first" to ("first position" to { it[2] = page(ByteArray(0), 0, 960, 7, 2) }),
            "OpusHead as sound" to ("first position" to { it.add(2, page(it[0].body, 0, 0, 7, 2)); it.forEachIndexed { i, p -> p.sequence = i } }),
        )
        for ((name, case) in cases) {
            val f = broken(case.second)
            assertNotNull(name, check(f, sound))
            assertEquals(name, case.first, refused(f))
        }
        for (off in listOf(-sound / 33, -sound / 200, -3, -1, 1, 3, sound / 200, sound / 33)) assertEquals("$off", "length", check(good, sound + off))
    }

    @Test fun aSingleWrongByteIsFound() {
        for (at in good.indices step 37) {
            val f = good.copyOf().also { it[at] = (it[at] + 1).toByte() }
            assertNotNull("$at", check(f, sound))
        }
        assertEquals("headers", refused(good.copyOf().also { it[40]++ }))
        assertEquals("headers", refused(good.copyOf().also { it[60]++ }))
        for (cut in listOf(0, 5, 30, 46, 47, 60, 97)) assertEquals("$cut", "headers", refused(good.copyOf(cut)).let { if (it == "no sound") "headers" else it })
        for (cut in good.indices step 91) assertNotNull("$cut", check(good.copyOf(cut), sound))
        assertNotNull(check(good + 0, sound))
        assertNotNull(check(good + ByteArray(4096), sound))
        assertNull("libsndfile reads over it", refused(good + ByteArray(4096)))
        assertNull(refused(good.copyOf(good.size - 20)))
        assertEquals("headers", refused("ID3 not an Ogg file at all, but long enough to be one".toByteArray()))
        assertEquals("headers", refused(page("\u0001vorbis".toByteArray() + ByteArray(23), OggOpus.BOS, 0, 7, 0).bytes))
    }

    @Test fun filesOfOtherAppsPass() {
        val h = pages(good)
        val head = h[0]
        fun file(vararg p: P) = p.toList().file()
        // Tags over several pages (a cover picture), a packet over two pages, a start later than 0, a missing granule on a page without an end.
        val tags = "OpusTags".toByteArray() + byteArrayOf(3, 0, 0, 0) + "app".toByteArray() + byteArrayOf(1, 0, 0, 0) + ByteArray(400)
        val t1 = page(tags.copyOf(255), 0, -1, 7, 1, listOf(255))
        val t2 = page(tags.copyOfRange(255, tags.size), OggOpus.CONTINUED, 0, 7, 2)
        val big = packet(600)
        val a = page(packet() + big.copyOf(510), 0, 48_000 + 960, 7, 3, listOf(60, 255, 255))
        val b = page(big.copyOfRange(510, 600), OggOpus.CONTINUED, 48_000 + 1920, 7, 4)
        val c = page(packet(), OggOpus.EOS, 48_000 + 2000, 7, 5)
        assertNull(refused(file(head, t1, t2, a, b, c)))
        assertEquals("position", refused(file(head, t1, t2, a, page(big.copyOfRange(510, 600), OggOpus.CONTINUED, 48_000 + 1919, 7, 4), c)))
        // Stereo music at 48 kHz, 20 ms CELT; short enough for one page that is the first and the last.
        val stereo = page("OpusHead".toByteArray() + byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0), OggOpus.BOS, 0, 7, 0)
        assertNull(refused(file(stereo, h[1], page(packet(90, 0xFC), OggOpus.EOS, 700, 7, 2))))
        assertEquals("first position", refused(file(stereo, h[1], page(packet(90, 0xFC), OggOpus.EOS, 961, 7, 2))))
        // The position of an only page is where the sound ends, which is not before it starts. At the start there is none, but it can be read.
        for ((end, said) in listOf(0L to "first position", 311L to "first position", 312L to null, 313L to null, 960L to null))
            assertEquals("$end", said, refused(file(stereo, h[1], page(packet(90, 0xFC), OggOpus.EOS, end, 7, 2))))
        // Surround: a longer OpusHead.
        val six = "OpusHead".toByteArray() + byteArrayOf(1, 6, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 1, 4, 2, 0, 4, 1, 2, 3, 5)
        assertNull(refused(file(page(six, OggOpus.BOS, 0, 7, 0), h[1], page(packet(), 0, 960, 7, 2))))
        assertFalse(refused(file(page(six.copyOf(26), OggOpus.BOS, 0, 7, 0), h[1], page(packet(), 0, 960, 7, 2))) == null)
        // A damaged page in the middle is a gap, not a refusal.
        assertNull(refused(h.map { it.copy() }.also { it[4].bytes[60]++ }.file()))
    }

    /** The middle of a packet whose start is missing, then a page that starts anew: its first packet counts. */
    @Test fun aPageAfterTheRestOfALostPacket() {
        val h = pages(good)
        fun file(vararg p: P) = (h.take(2) + p).file()
        val rest = page(packet(600).copyOf(255), OggOpus.CONTINUED, -1, 7, 2, listOf(255))
        assertNull(refused(file(rest, page(packet(), 0, 960, 7, 3))))
        assertEquals("first position", refused(file(rest, page(packet() + packet(), 0, 960, 7, 3, listOf(60, 60)))))
        // The end of the lost packet stands on the page: only what follows it counts.
        val tail = packet(90) + packet()
        assertNull(refused(file(rest, page(tail, OggOpus.CONTINUED, 960, 7, 3, listOf(90, 60)))))
        assertEquals("first position", refused(file(rest, page(tail, OggOpus.CONTINUED, 959, 7, 3, listOf(90, 60)))))
    }

    private companion object { const val REAL_CRC = -0x1978c985 }
}
