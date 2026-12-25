package io.github.stopthinkingman.kirok

import android.system.ErrnoException
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain
import io.github.stopthinkingman.kirok.report.ReportModel
import io.github.stopthinkingman.kirok.report.ReportPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

/** The table of specification 4.1, written out a second time: what is reported and what is not, for every domain and code. */
class ReportPolicyTest {
    private val request = "bad_request http_4xx http_5xx timeout bad_response "
    private val network = "wifi_wait not_configured offline auth auth_expired payment precondition rate_limited unsupported no_space "
    private val waiting = "wifi_wait charge_wait no_consent bridge_changed engine_not_ready too_long budget_exceeded audio_missing audio_permission folder_hold engine_changed no_space "
    private val bridge = (request + "invalid_output summary_parse") to (network + "queue_full busy provider_unavailable body_too_large not_found template_missing")

    /** domain → reported, not reported. Everything else is reported as "other". */
    private val table = mapOf(
        "transcribe_gemini" to ((request + "out_of_memory lost_response interaction_failed empty_audio file_failed file_timeout poll_timeout not_found") to (waiting + network + "interaction_gone")),
        "transcribe_mai" to ((request + "out_of_memory lost_response not_found body_too_large invalid_audio convert_failed converted_too_large convert_invalid empty_audio unsupported_pcm store")
            to (waiting + network + "bad_endpoint audio_too_large no_audio")),
        "transcribe_ondevice" to ("out_of_memory lost_response model_unknown audio_decode engine_failed vad_unknown engine_unsupported hash_mismatch"
            to (waiting + "model_not_ready vad_missing download_failed")),
        "transcribe_pc" to ((request + "out_of_memory lost_response upload_failed transcribe_failed transcribe_timeout job_failed")
            to (waiting + network + "transcribe_disabled transcribe_busy body_too_large job_missing still_running")),
        "summary" to bridge, "correct" to bridge, "ask" to bridge,
        "backup_pc" to ((request + "length_required hash_mismatch incomplete_body missing_objects backup_failed too_large staging export_failed corrupt")
            to (network + "backup_disabled audio_disabled backup_quota_exceeded busy unsupported_format suspicious_shrink body_too_large not_found secret key_lost password folder_lost")),
        "backup_drive" to ((request + "auth_config file_id too_large staging export_failed missing_objects hash_mismatch corrupt")
            to (network + "needs_reconnect quota_full no_gms auth_other session_expired not_found busy secret key_lost password folder_lost")),
        "diarize" to ("failed" to "interrupted no_model too_long no_space no_memory no_speakers no_audio transcript_changed has_names off cancelled time_limit"),
        "voice" to ("timeout decode embed store" to "too_short inconsistent audio_open"),
        "update" to ("hash_mismatch install_failed" to (network + "download_failed")),
        "db" to ("migration_failed" to "no_space"),
        "crash" to ("uncaught native_exit anr" to ""),
    )

    private fun words(s: String) = s.split(' ').filter { it.isNotEmpty() }.toSet()

    @Test fun everyDomainAndCode() {
        assertEquals(ReportDomain.entries.map { it.wire }.toSet(), table.keys)
        val known = ReportCode.entries.map { it.wire }.toSet()
        val bug = IllegalStateException("x")
        var checked = 0
        for (d in ReportDomain.entries) {
            val (report, skip) = table.getValue(d.wire).let { words(it.first) to words(it.second) }
            assertEquals("${d.wire}: unknown words", emptySet<String>(), (report + skip) - known)
            assertEquals("${d.wire}: in both", emptySet<String>(), report intersect skip)
            for (c in ReportCode.entries) {
                val want = when (c.wire) { in skip -> null; in report -> c.wire; else -> "other" }
                assertEquals("${d.wire}/${c.wire}", want, ReportPolicy.decide(d, c, error = bug)?.wire)
                checked++
            }
        }
        assertEquals(ReportDomain.entries.size * ReportCode.entries.size, checked)
    }

    @Test fun aBrokenConnectionIsOnlyNewsWhereThereIsNone() {
        val wrapped = IllegalStateException(RuntimeException(IOException("x")))
        for (d in ReportDomain.entries) {
            val network = d.wire.startsWith("backup") || d.wire in setOf("transcribe_gemini", "transcribe_mai", "transcribe_pc", "summary", "correct", "ask", "update")
            assertEquals(d.wire, network, ReportPolicy.decide(d, ReportCode.OTHER, error = wrapped) == null)
            if (d != ReportDomain.CRASH) assertNull(d.wire, ReportPolicy.decide(d, ReportCode.OTHER, error = RuntimeException(FileNotFoundException("x"))))
        }
        assertNull(ReportPolicy.decide(ReportDomain.SUMMARY, ReportCode.BAD_RESPONSE, error = wrapped))
        assertEquals(ReportCode.AUDIO_DECODE, ReportPolicy.decide(ReportDomain.TRANSCRIBE_ONDEVICE, ReportCode.AUDIO_DECODE, error = wrapped))
    }

    /** The android.jar of these tests has constructors that do nothing. */
    private fun errno(n: Int) = ErrnoException("write", n).also { e ->
        ErrnoException::class.java.getField("errno").apply { isAccessible = true }.setInt(e, n)
        assertEquals(n, e.errno)
    }

    /** Turning a recording into a file for MAI happens on the phone: a failure to read or write there is no lost connection. */
    @Test fun theConversionForMaiIsWorkOfThePhone() {
        val conversion = listOf("convert_failed", "convert_invalid", "converted_too_large", "empty_audio", "unsupported_pcm")
        fun decide(d: ReportDomain, code: String, cause: Throwable) =
            ReportPolicy.decide(d, ReportCode.entries.single { it.wire == code }, error = EngineException("m", cause = cause))?.wire
        val mai = ReportDomain.TRANSCRIBE_MAI
        for (c in conversion) {
            assertEquals(c, decide(mai, c, IOException("x")))
            assertEquals("another number", c, decide(mai, c, IOException("x", errno(5))))
            assertNull(c, decide(mai, c, FileNotFoundException("x")))
            assertNull(c, decide(mai, c, IOException("x", errno(28))))
        }
        for (c in listOf("bad_response", "http_5xx", "timeout", "invalid_audio", "lost_response", "other")) assertNull(c, decide(mai, c, IOException("x")))
        assertNull("Gemini says this from afar", decide(ReportDomain.TRANSCRIBE_GEMINI, "empty_audio", IOException("x")))
    }

    /** What was sent is written down on this phone: a file that is not there is one the app has lost. */
    @Test fun theLogOfWhatWasSentIsAFileOfTheApp() {
        fun decide(cause: Throwable, d: ReportDomain = ReportDomain.TRANSCRIBE_MAI) = ReportPolicy.decide(d, ReportCode.STORE, error = EngineException("m", cause = cause))
        for (e in listOf(IOException("x"), FileNotFoundException("x"), IOException("x", errno(5)), IllegalStateException("x"))) assertEquals("$e", ReportCode.STORE, decide(e))
        assertNull(decide(IOException("x", errno(28))))
        assertNull("nothing like it elsewhere", decide(IOException("x"), ReportDomain.TRANSCRIBE_GEMINI))
    }

    @Test fun aFullDiskIsSeenByItsNumber() {
        for (d in ReportDomain.entries.filter { it != ReportDomain.CRASH }) assertNull(d.wire, ReportPolicy.decide(d, ReportCode.OTHER, error = RuntimeException(errno(28))))
        assertEquals(ReportCode.FAILED, ReportPolicy.decide(ReportDomain.DIARIZE, ReportCode.FAILED, error = IOException("No space left on device", errno(5))))
    }

    @Test fun aLostAnswerWithoutAReasonIsNot() {
        fun lost(e: Throwable?) = ReportPolicy.decide(ReportDomain.TRANSCRIBE_MAI, ReportCode.LOST_RESPONSE, error = e)
        assertNull(lost(null))
        assertNull(lost(EngineException("m", reportCode = ReportCode.LOST_RESPONSE)))
        assertNull(lost(EngineException("m", cause = UnknownHostException("x"))))
        assertEquals(ReportCode.LOST_RESPONSE, lost(EngineException("m", cause = IllegalStateException("x"))))
        assertEquals(ReportCode.LOST_RESPONSE, lost(NullPointerException()))
    }

    @Test fun keysLimitsAndPaymentByNumber() {
        for (d in ReportDomain.entries.filter { it.network }) for (n in listOf(401, 402, 403, 429)) {
            assertNull("${d.wire} $n", ReportPolicy.decide(d, ReportCode.OTHER, n))
            assertNull("${d.wire} $n", ReportPolicy.decide(d, ReportCode.BAD_REQUEST, n))
        }
        assertEquals(ReportCode.HTTP_5XX, ReportPolicy.decide(ReportDomain.TRANSCRIBE_MAI, ReportCode.HTTP_5XX, 503))
    }

    @Test fun aModelTheUserTypedMayNotExist() {
        fun typed(code: ReportCode, n: Int, m: ReportModel) = ReportPolicy.decide(ReportDomain.TRANSCRIBE_MAI, code, n, model = m)
        assertNull(typed(ReportCode.BAD_REQUEST, 400, ReportModel.CUSTOM))
        assertNull(typed(ReportCode.NOT_FOUND, 404, ReportModel.CUSTOM))
        assertEquals(ReportCode.INVALID_AUDIO, typed(ReportCode.INVALID_AUDIO, 400, ReportModel.CUSTOM))
        assertEquals(ReportCode.HTTP_5XX, typed(ReportCode.HTTP_5XX, 500, ReportModel.CUSTOM))
        assertEquals(ReportCode.BAD_REQUEST, typed(ReportCode.BAD_REQUEST, 400, ReportModel.MAI_TRANSCRIBE_2_5))
        assertEquals(ReportCode.NOT_FOUND, typed(ReportCode.NOT_FOUND, 404, ReportModel.MAI_TRANSCRIBE_2_5))
    }

    @Test fun stoppingAndFullDisksAreNoDefects() {
        for (d in ReportDomain.entries.filter { it != ReportDomain.CRASH }) {
            assertNull(ReportPolicy.decide(d, ReportCode.OTHER, error = CancellationException()))
            assertNull(ReportPolicy.decide(d, ReportCode.OTHER, error = RuntimeException(android.database.sqlite.SQLiteFullException())))
            assertNull(ReportPolicy.decide(d, ReportCode.OTHER, error = RuntimeException(WifiOnlyHoldException())))
        }
        // A crash is one whatever caused it.
        assertEquals(ReportCode.UNCAUGHT, ReportPolicy.decide(ReportDomain.CRASH, ReportCode.UNCAUGHT, error = FileNotFoundException("x")))
    }

    @Test fun aCircleOfCausesEnds() {
        val a = RuntimeException("a"); val b = RuntimeException("b", a); a.initCause(b)
        assertEquals(listOf<Throwable>(a, b), ReportPolicy.causes(a))
        var deep: Throwable = RuntimeException("0")
        repeat(30) { deep = RuntimeException("${it + 1}", deep) }
        assertEquals((30 downTo 21).map { "$it" }, ReportPolicy.causes(deep).map { it.message })
    }
}
