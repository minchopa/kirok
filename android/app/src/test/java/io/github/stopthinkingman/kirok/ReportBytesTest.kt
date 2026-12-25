package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.report.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * testdata/report-app-bytes.tsv holds reports byte for byte as this app writes them, for the tests of the relay, which takes a
 * body only when it is to the letter what its own writer would make of it. Everything in them is made up.
 */
class ReportBytesTest {
    private val app = ReportApp(VersionName("0.12.0"), 24, ReportFlavor.GITHUB, BuildId("0123abc"))
    private val device = ReportDevice(36, ReportAbi.ARM64, DeviceMaker("samsung"), DeviceModel("SM-X000"))
    private val own = ClassName.APP

    private fun builder(app: ReportApp = this.app, device: ReportDevice = this.device) = ReportBuilder(app, device) { 1_798_000_000_000L }
    private fun <T : Throwable> T.at(vararg frames: Triple<String, String, Int>) =
        apply { stackTrace = frames.map { (c, m, l) -> StackTraceElement(c, m, "Made.kt", l) }.toTypedArray() }

    private class Inner(cause: Throwable? = null) : Exception("made up", cause)

    private val deep = arrayOf(
        Triple("${own}made.Up\$Inner\$work\$1", "invokeSuspend", 57), Triple("${own}made.Up\$Inner", "<init>", -1), Triple("${own}made.Up", "<clinit>", 3),
        Triple("${own}made.Up", "lambda\$work\$0", 0), Triple("java.lang.Thread", "sleep", -2), Triple("com.unknown.Thing", "run", 5), Triple("kotlinx.coroutines.DispatchedTask", "run", 99_999),
    )

    /** As long as a report may be with the highest count: what does not fit is cut off frame by frame. */
    private fun longest(): Report {
        fun made(pad: Int) = builder().crash(IllegalStateException("made up").at(*Array(30) { Triple(own + "made." + "A".repeat(140), "m".repeat(when (it) { 0 -> minOf(pad, 160); 1 -> maxOf(1, pad - 160); else -> 100 }), 99_999) }))
        return (1..320).asSequence().map(::made).maxBy { Report.encode(it.copy(count = Report.MAX_COUNT)).length }
    }

    private fun reports(): Map<String, Report> {
        val b = builder()
        val chain = Inner(IllegalStateException("made up", java.io.IOException("made up").at(*deep))).at(Triple("${own}made.Outer", "run", 1))
        val out = linkedMapOf(
            "crash" to b.crash(chain),
            "crash without a stack" to b.crash(OutOfMemoryError("made up").at()),
            "crash as long as can be" to longest(),
            "crash as long as can be, 999 times" to longest().copy(count = Report.MAX_COUNT),
            "native_exit" to b.exit(ProcessEnd(false, ReportStage.VOICE_EMBED, 5, 11, 1_798_000_000_000L)),
            "native_exit without a signal" to b.exit(ProcessEnd(false, ReportStage.IDLE, 4, -1, 1_798_000_000_000L)),
            "anr" to b.exit(ProcessEnd(true, ReportStage.ONDEVICE_STT, 6, 0, 1_798_000_000_000L)),
            "error with everything" to b.error(ReportDomain.TRANSCRIBE_MAI, ReportCode.HTTP_5XX, 520, chain, ReportModel.MAI_TRANSCRIBE_2_5),
            "error with nothing" to b.error(ReportDomain.SUMMARY, ReportCode.TIMEOUT, null, null, null),
            "error after 201" to b.error(ReportDomain.TRANSCRIBE_MAI, ReportCode.BAD_RESPONSE, 201, chain, null),
            "error after 299" to b.error(ReportDomain.TRANSCRIBE_MAI, ReportCode.BAD_RESPONSE, 299, chain, null),
            "error, unknown phone, the edition of Play" to builder(app.copy(flavor = ReportFlavor.PLAY), ReportDevice(33, ReportAbi.ARM, ReportBuilder.maker("?"), ReportBuilder.model("a phone of (someone)")))
                .error(ReportDomain.VOICE, ReportCode.STORE, null, Inner().at(), ReportModel.CUSTOM),
        )
        // Every word of the fixed lists once at least.
        val domains = ReportDomain.entries - ReportDomain.CRASH
        ReportCode.entries.forEachIndexed { i, code ->
            out["code ${code.wire}"] = builder(device = device.copy(abi = ReportAbi.entries[i % ReportAbi.entries.size]))
                .error(domains[i % domains.size], code, null, null, ReportModel.entries[i % ReportModel.entries.size])
        }
        for (s in ReportStage.entries) out["stage ${s.wire}"] = b.exit(ProcessEnd(false, s, 5, 6, 1_798_000_000_000L))
        return out.entries.withIndex().associate { (i, e) -> e.key to e.value.copy(reportId = ReportId("%08x-0000-4000-8000-000000000000".format(i + 1))) }
    }

    @Test fun theFileHoldsWhatTheAppWrites() {
        val all = reports()
        val text = "# name, fingerprint, body; one report a line, between tabs. Made by ReportBytesTest of the app, not by hand.\n" +
            all.entries.joinToString("") { (name, r) -> "$name\t${ReportBuilder.fingerprint(r)}\t${Report.encode(r)}\n" }
        val now = File("build/report-app-bytes.tsv").apply { parentFile!!.mkdirs(); writeText(text) }
        val kept = File("../../testdata/report-app-bytes.tsv")
        assertTrue("old: copy android/app/${now.path} to testdata/ and run the tests of the relay", kept.isFile && kept.readText() == text)
    }

    /** That the file has in it what it is for. */
    @Test fun whatIsInIt() {
        val all = reports()
        for ((name, r) in all) assertEquals(name, r, ReportScrub.check(Report.encode(r)))
        assertEquals(ReportKind.entries.toSet(), all.values.map { it.kind }.toSet())
        assertEquals(ReportDomain.entries.toSet(), all.values.map { it.domain }.toSet())
        assertEquals(ReportModel.entries.toSet(), all.values.mapNotNull { it.engineModel }.toSet())
        val crash = all.getValue("crash")
        assertEquals(listOf("java.io.IOException", "java.lang.IllegalStateException", "${own}ReportBytesTest\$Inner"), crash.exceptions.map { it.value })
        assertEquals(listOf(57, -1, 3, 0, -2, 0, 99_999), crash.frames.map { it.l })
        assertTrue(crash.frames.map { it.m.value }.containsAll(listOf("<init>", "<clinit>", "other")))
        val bare = Report.encode(all.getValue("error with nothing"))
        assertTrue(bare, "\"exceptions\":[],\"frames\":[],\"count\":1" in bare && listOf("httpStatus", "engineModel", "stage", "exit").none { "\"$it\"" in bare })
        for (n in listOf("error after 201", "error after 299")) assertEquals(null, all.getValue(n).httpStatus)
        assertEquals(Report.MAX_BYTES, Report.encode(all.getValue("crash as long as can be, 999 times")).length)
    }
}
