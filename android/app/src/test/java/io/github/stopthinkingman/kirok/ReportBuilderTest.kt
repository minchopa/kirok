package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.report.Report
import io.github.stopthinkingman.kirok.report.ReportBuilder
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain
import io.github.stopthinkingman.kirok.report.ReportScrub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a report takes from a chain of causes. */
class ReportBuilderTest {
    private fun at(e: Throwable, name: String) = e.apply { stackTrace = arrayOf(StackTraceElement("java.At", name, null, 1)) }

    /** The innermost first; each has its own class and place. */
    private val chain: List<Throwable> = run {
        val a = at(ArithmeticException(), "a"); val b = at(IllegalStateException(a), "b"); val c = at(IllegalArgumentException(b), "c")
        val d = at(UnsupportedOperationException(c), "d"); val e = at(RuntimeException(d), "e")
        listOf(a, b, c, d, e)
    }

    private fun made(e: Throwable): List<Report> =
        ReportSamples.builder().let { listOf(it.crash(e), it.error(ReportDomain.DIARIZE, ReportCode.FAILED, null, e, null)) }

    @Test fun theInnermostCauseComesFirst() {
        fun names(n: Int) = made(chain[n - 1]).map { r -> r.exceptions.map { it.value.substringAfterLast('.') } }.distinct().single()
        val (a, b, c) = listOf("ArithmeticException", "IllegalStateException", "IllegalArgumentException")
        assertEquals(listOf(a), names(1))
        assertEquals(listOf(a, b), names(2))
        assertEquals(listOf(a, b, c), names(3))
        assertEquals(listOf(a, b, "UnsupportedOperationException"), names(4))
        assertEquals(listOf(a, b, "RuntimeException"), names(5))
    }

    @Test fun theFramesAreThoseOfTheInnermostCause() {
        for (e in chain) for (r in made(e)) assertEquals("a", r.frames.single().m.value)
        // Not those of another exception, which would be read as its own.
        val bare = IllegalStateException(ArithmeticException().apply { stackTrace = emptyArray() })
        for (r in made(bare)) assertEquals(0, r.frames.size)
    }

    @Test fun aCircleHasEachOnce() {
        val x = at(IllegalStateException("x"), "x"); val y = at(ArithmeticException("y"), "y"); x.initCause(y); y.initCause(x)
        for (r in made(x)) {
            assertEquals(listOf("java.lang.ArithmeticException", "java.lang.IllegalStateException"), r.exceptions.map { it.value })
            assertEquals("y", r.frames.single().m.value)
        }
    }

    /** An answer that came and could not be used: the number says nothing. */
    @Test fun successIsNoStatusOfAFailure() {
        fun status(n: Int?) = ReportSamples.builder().error(ReportDomain.TRANSCRIBE_MAI, ReportCode.BAD_RESPONSE, n, null, null).httpStatus
        for (n in listOf(200, 204, 299, null, 0, 600)) assertEquals("$n", null, status(n))
        for (n in listOf(302, 400, 520)) assertEquals(n, status(n))
    }

    /** The report goes out all the same, without the number, and the last look takes it. */
    @Test fun aFailureAfterASuccessIsStillReported() {
        val dir = java.nio.file.Files.createTempDirectory("reports").toFile()
        try {
            val reports = ReportSamples.reports(dir).apply { turnOn() }
            val e = IllegalStateException("x").apply { stackTrace = arrayOf(StackTraceElement("io.github.stopthinkingman.kirok.Made", "up", null, 1)) }
            val plain = ReportSamples.builder().error(ReportDomain.TRANSCRIBE_MAI, ReportCode.BAD_RESPONSE, null, e, null)
            for (n in listOf(200, 201, 299)) {
                reports.turnOff(); reports.turnOn()
                reports.error(ReportDomain.TRANSCRIBE_MAI, ReportCode.BAD_RESPONSE, n, e, null)
                val sent = reports.waiting().single()
                assertEquals("$n", plain.copy(reportId = sent.reportId), sent)
                assertEquals("0 in its place", ReportBuilder.fingerprint(plain), ReportBuilder.fingerprint(sent))
                val with = Report.encode(sent).replace("\"code\":\"bad_response\"", "\"code\":\"bad_response\",\"httpStatus\":$n")
                assertTrue(with != Report.encode(sent)); assertEquals("$n is no status of a report", null, ReportScrub.check(with))
            }
        } finally { dir.deleteRecursively() }
    }
}
