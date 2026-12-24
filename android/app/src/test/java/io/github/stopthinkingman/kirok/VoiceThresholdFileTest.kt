package io.github.stopthinkingman.kirok

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * Prints the report of [VoiceAcceptStats] for the segment vectors of `scripts/voice_threshold.py`:
 * `KIROK_VOICE_VECTORS=mic.tsv:call.tsv KIROK_VOICE_REPORT=report.txt`, and if wanted `KIROK_VOICE_WITHOUT=142,152` (again
 * without that person) and `KIROK_VOICE_LIMITS=0.90` (higher limits). Skipped without the first two. It judges nothing itself;
 * the limits are pinned by VoiceRules11Test and VoiceBookTest.
 */
class VoiceThresholdFileTest {
    @Test fun report() {
        val files = System.getenv("KIROK_VOICE_VECTORS").orEmpty().split(':').filter { it.isNotBlank() }.map(::File)
        val out = System.getenv("KIROK_VOICE_REPORT")
        assumeTrue("no vectors", files.isNotEmpty() && files.all { it.isFile } && out != null)
        val segments = files.flatMap { it.readLines() }.map { line ->
            val (person, sex, clip, channel, ms, vector) = line.split('\t')
            val b = ByteBuffer.wrap(Base64.getDecoder().decode(vector)).order(ByteOrder.LITTLE_ENDIAN)
            VoiceAcceptStats.Segment(person.toInt(), sex, clip.toInt(), channel, ms.toLong(), FloatArray(b.remaining() / 4) { b.float })
        }
        fun list(name: String) = System.getenv(name).orEmpty().split(',').filter { it.isNotBlank() }
        val leaveOut = list("KIROK_VOICE_WITHOUT").map { it.toInt() }
        val higher = list("KIROK_VOICE_LIMITS").map { it.toDouble() }
        File(out!!).writeText(buildString {
            // As little speech as may be stored at all, and as much as is ever used.
            for (without in listOf(null) + leaveOut) for (clips in listOf(2, 5)) {
                val voices = VoiceAcceptStats.voices(segments.filter { it.person != without }, clips)
                VoiceAcceptStats.report(voices, higher).forEach { appendLine("without=${without ?: "nobody"}|clips=$clips|$it") }
            }
        })
    }

    private operator fun <T> List<T>.component6() = this[5]
}
