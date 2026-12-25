package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.SummaryParseException
import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.report.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.File
import java.util.Random
import java.util.zip.ZipFile

/** G2: nothing personal can get into a report, and no report of a real defect is lost for its names. */
class ReportLeakTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun assertClean(text: String) {
        for (c in ReportSamples.canaries) assertTrue("found $c", c !in text)
        for (part in listOf("canary", "표식")) assertTrue(part, part !in text)
        assertTrue(text.all { it.code in 0x20..0x7E })
        assertTrue(text.length <= Report.MAX_BYTES)
    }

    /** Every failure of every client, with canaries wherever it carries a text. */
    @Test fun noTextOfAnExceptionIsInAReport() {
        val all = ReportSamples.canaries.joinToString(" ")
        val e = ReportSamples.poisoned()
        val failures: List<Triple<ReportDomain, ReportCodes.Failure, Throwable>> = listOf(
            EngineException(all, cause = e), EngineException("이 기기에서 전사하지 못했습니다: $all", true, cause = e, reportCode = ReportCode.ENGINE_FAILED),
            GeminiException.Http(400, "{\"error\":{\"message\":\"$all\"}}".padEnd(500, 'x')), GeminiException.Http(503, all),
            GeminiException.InteractionFailed(all), GeminiException.FileProcessingFailed(all), GeminiException.Protocol(all), e,
        ).map { Triple(ReportDomain.TRANSCRIBE_GEMINI, ReportCodes.transcribe(it), it) } + listOf(
            BridgeException.Api(500, all, all), BridgeException.Api(200, "invalid_output", all), BridgeException.Protocol(all), SummaryParseException(all), e,
        ).flatMap { x -> listOf(ReportDomain.SUMMARY, ReportDomain.CORRECT, ReportDomain.ASK).map { Triple(it, ReportCodes.bridge(x), x) } +
            Triple(ReportDomain.BACKUP_PC, ReportCodes.backupPc(x), x) } + listOf(
            DriveException.Api(500, all), DriveException.Protocol(all), e,
        ).map { Triple(ReportDomain.BACKUP_DRIVE, ReportCodes.backupDrive(it), it) } + ReportDomain.entries.map { Triple(it, ReportCodes.Failure(ReportCode.OTHER), e) }
        for ((domain, f, x) in failures) {
            val dir = tmp.newFolder(); val r = ReportSamples.reports(dir); r.turnOn()
            ReportSamples.installed(r) { ErrorReporter.report(domain, f.code, f.httpStatus, x, ReportModel.CUSTOM.takeIf { f.httpStatus != 400 }) }
            CrashCatcher(r, null).uncaughtException(Thread.currentThread(), x)
            assertEquals("$domain ${x.javaClass.simpleName}", 2, r.waiting().size)
            dir.walkTopDown().filter { it.isFile }.forEach { assertClean(it.name); if (it.name != "stage") assertClean(it.readText().replace("\n", " ")) }
        }
    }

    /** Names of classes, methods and phones are texts too. */
    @Test fun namesThatAreNotNamesBecomeOther() {
        for (c in ReportSamples.canaries) {
            // These two have the form of a model, which comes from the maker of the phone and nowhere else.
            if (c != "canary-search-word" && c != "010-1234-5678") {
                assertEquals("other", ReportBuilder.maker(c).value); assertEquals("other", ReportBuilder.model(c).value)
            }
            assertEquals(ReportModel.CUSTOM, ReportCodes.model(c))
            // And these that of a method: names are made by the compiler.
            if (c.all { it.isLetterOrDigit() && it.code < 128 || it == '-' }) continue
            val e = IllegalStateException(c).apply { stackTrace = arrayOf(
                StackTraceElement(c, c, c, 1), StackTraceElement("android.x.$c", "ok", c, 2), StackTraceElement("java.lang.Thread", c, c, 3),
            ) }
            val r = ReportSamples.builder().crash(e)
            for (f in r.frames) assertTrue("$c ${f.c.value}#${f.m.value}", f == ReportFrame.OTHER || ReportScrub.check(Report.encode(r)) == null)
        }
        assertEquals("SM-X000", ReportBuilder.model("SM-X000").value); assertEquals("samsung", ReportBuilder.maker("Samsung").value)
    }

    /** Seven digits in a row are a phone number anywhere else. */
    @Test fun aModelNumberIsKeptAndAPhoneNumberIsNot() {
        fun sent(maker: String, model: String): ReportDevice {
            val phone = ReportSamples.device.copy(maker = ReportBuilder.maker(maker), model = ReportBuilder.model(model))
            val text = Report.encode(ReportBuilder(ReportSamples.app, phone) { ReportSamples.NOW }.crash(IllegalStateException()))
            return ReportScrub.check(text)!!.device
        }
        for (m in listOf("2201116SG", "12345678")) assertEquals(m, sent("xiaomi", m).model.value)
        for (m in listOf("123456789", "01012345678")) assertEquals("other", sent("xiaomi", m).model.value)
        assertEquals("other", sent("x1234567", "SM-X000").maker.value); assertEquals("x123456", sent("x123456", "SM-X000").maker.value)
    }

    @Test fun theLastCheckRefusesTheWholeReport() {
        val good = ReportSamples.builder().crash(IllegalStateException())
        fun withClass(s: String) = Report.encode(good.copy(frames = listOf(ReportFrame(ClassName("android.$s"), MethodName("m"), 1)), exceptions = emptyList()))
        for (ok in listOf("extractor.mp3.Mp3Extractor", "ask-abc", "task-1", "a.access1462993667")) assertNotNull(ok, ReportScrub.check(withClass(ok)))
        for (bad in listOf("AI" + "zaX", "gh" + "p_x", "ya" + "29.x", "Bear" + "er", "x.ts" + ".net", "www.x.com", "call.m" + "4a", "10.0.0.1", "s" + "k-abc", "a.s" + "k-abc"))
            assertNull(bad, ReportScrub.check(withClass(bad)))
        val text = Report.encode(good)
        assertNotNull(ReportScrub.check(text))
        assertNull(ReportScrub.check(text.dropLast(1) + ",\"note\":\"x\"}"))
        assertNull(ReportScrub.check(text.replace("samsung", "삼성")))
        assertNull(ReportScrub.check(text + " "))
        assertNull(ReportScrub.check(text.replace("\"schema\":1", "\"schema\":2")))
        assertNull(ReportScrub.check(text.replace("\"count\":1", "\"count\":\"1\"")))
    }

    private fun Random.text(max: Int): String {
        val pool = "abcXYZ019._-$<>@:/ 한글\n\"\\\u0000" + "é"
        return if (nextInt(6) == 0) ReportSamples.canaries[nextInt(ReportSamples.canaries.size)] else (0..nextInt(max)).map { pool[nextInt(pool.length)] }.joinToString("")
    }

    @Test fun tenThousandRandomErrorsAllMakeAValidReport() {
        val rnd = Random(12)
        val prefixes = listOf("", "android.", "io.github.stopthinkingman.kirok.", "java.", "com.google.")
        repeat(10_000) { i ->
            val e = IllegalStateException(rnd.text(50), RuntimeException(rnd.text(50))).apply {
                stackTrace = Array(rnd.nextInt(60)) { StackTraceElement(prefixes[rnd.nextInt(5)] + rnd.text(250), rnd.text(200), rnd.text(9), rnd.nextInt()) }
                cause!!.stackTrace = if (rnd.nextBoolean()) emptyArray() else stackTrace
            }
            val b = ReportBuilder(ReportSamples.app, ReportDevice(33 + rnd.nextInt(13), ReportAbi.ARM, ReportBuilder.maker(rnd.text(30)), ReportBuilder.model(rnd.text(40))))
            val r = if (i % 2 == 0) b.crash(e) else b.error(ReportDomain.entries[rnd.nextInt(14)], ReportCode.OTHER, rnd.nextInt(700), e, null)
            val text = Report.encode(r)
            assertEquals(r, Report.decode(text))
            assertTrue(text.length <= Report.MAX_BYTES && text.all { it.code in 0x20..0x7E })
            assertTrue(text, "한" !in text && "@" !in text && "/" !in text)
        }
    }

    // ---- real names

    /** Class and method names of a class file: the constant pool holds them, and no class has to be loaded for it. */
    private fun names(bytes: ByteArray): Pair<String, List<String>> = DataInputStream(bytes.inputStream()).use { d ->
        d.readInt(); d.readInt()
        val n = d.readUnsignedShort()
        val utf = arrayOfNulls<String>(n); val ref = IntArray(n)
        var i = 1
        while (i < n) {
            when (val tag = d.readUnsignedByte()) {
                1 -> utf[i] = d.readUTF()
                3, 4 -> d.readInt()
                5, 6 -> { d.readLong(); i++ }
                7, 8, 16, 19, 20 -> ref[i] = d.readUnsignedShort()
                9, 10, 11, 12, 17, 18 -> d.readInt()
                15 -> { d.readByte(); d.readShort() }
                else -> error("tag $tag")
            }
            i++
        }
        d.readUnsignedShort()
        val self = utf[ref[d.readUnsignedShort()]]!!.replace('/', '.')
        d.readUnsignedShort(); repeat(d.readUnsignedShort()) { d.readUnsignedShort() }
        fun members(): List<String> = List(d.readUnsignedShort()) {
            d.readUnsignedShort(); val name = utf[d.readUnsignedShort()]!!; d.readUnsignedShort()
            repeat(d.readUnsignedShort()) { d.readUnsignedShort(); d.skipBytes(d.readInt()) }
            name
        }
        members()
        self to members()
    }

    private val built: List<Pair<String, List<String>>> by lazy {
        System.getProperty("java.class.path").split(File.pathSeparator).map(::File).filter { "UnitTest" !in it.path }.flatMap { f ->
            when {
                f.isDirectory -> f.walkTopDown().filter { it.extension == "class" }.map { names(it.readBytes()) }.toList()
                f.extension == "jar" && f.isFile -> ZipFile(f).use { z ->
                    z.entries().asSequence().filter { it.name.endsWith(".class") && !it.name.startsWith("META-INF") && "module-info" !in it.name }
                        .map { names(z.getInputStream(it).readBytes()) }.toList()
                }
                else -> emptyList()
            }
        }.filter { (c, _) -> ClassName.of(c).value != "other" || c.startsWith(ClassName.APP) }
    }

    @Test fun noNameOfTheAppOrItsLibrariesCostsAReport() {
        val own = built.filter { it.first.startsWith(ClassName.APP) }
        assertTrue("${own.size} of ${built.size}", own.size > 1500 && built.size > 5000)
        assertTrue(own.any { it.first == ClassName.APP + "report.Report" })
        for ((c, methods) in own) {
            assertEquals(c, ClassName.of(c).value)
            for (m in methods) assertEquals("$c#$m", m, MethodName.of(m).value)
        }
        val b = ReportSamples.builder()
        for (chunk in built.flatMap { (c, ms) -> ms.distinct().map { StackTraceElement(c, it, null, 7) } }.chunked(10)) {
            val r = b.crash(IllegalStateException().apply { stackTrace = chunk.toTypedArray() })
            assertNotNull(chunk.toString(), ReportScrub.check(Report.encode(r)))
        }
    }

    @Test fun everyExceptionOfTheAppHasItsName() {
        val own = built.map { it.first }.filter { it.startsWith(ClassName.APP) && Regex("(Exception|Error|MissingJob|FolderDisabled|RangeRejected|PausedForWifi)($|\\$)").containsMatchIn(it) }
        assertTrue("$own", own.size > 20)
        for (c in own) assertEquals(c, ClassName.of(c).value)
    }

    @Test fun theLongestNamesAreCutToSize() {
        val c = ClassName.APP + "x".repeat(200 - ClassName.APP.length)
        val e = IllegalStateException().apply { stackTrace = Array(30) { StackTraceElement(c, "m".repeat(160), null, 99_999) } }
        val r = ReportSamples.builder().crash(e)
        assertTrue("${r.frames.size}", r.frames.size in 10..29)
        val most = Report.encode(r.copy(count = Report.MAX_COUNT))
        assertTrue("${most.length}", most.length <= Report.MAX_BYTES)
        assertNotNull(ReportScrub.check(most))
        assertEquals("the innermost calls stay", c, r.frames.first().c.value)
    }

    @Test fun tenThousandValidReportsPass() {
        val rnd = Random(3)
        val letters = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun word(n: Int) = (0..rnd.nextInt(n)).map { letters[rnd.nextInt(letters.length)] }.joinToString("")
        repeat(10_000) {
            // Of random letters some are a forbidden word; the names of a program are not.
            val c = listOf(ClassName.APP, "android.", "java.", "okhttp3.")[rnd.nextInt(4)] + "p.A" + word(20).lowercase() + "$" + rnd.nextInt(9)
            val r = Report(
                reportId = ReportId(java.util.UUID(rnd.nextLong() and 0xF000L.inv() or 0x4000L, rnd.nextLong() ushr 2 or Long.MIN_VALUE).toString()),
                kind = ReportKind.ERROR, app = ReportSamples.app.copy(versionCode = 1 + rnd.nextInt(99_999), buildId = BuildId("%012x".format(rnd.nextLong() ushr 16))),
                device = ReportSamples.device, domain = ReportDomain.entries[rnd.nextInt(14)], code = ReportCode.entries[rnd.nextInt(ReportCode.entries.size)],
                httpStatus = (400 + rnd.nextInt(200)).takeIf { rnd.nextBoolean() }, engineModel = ReportModel.entries[rnd.nextInt(10)].takeIf { rnd.nextBoolean() },
                exceptions = listOf(ClassName(c)), frames = List(rnd.nextInt(12)) { ReportFrame(ClassName(c), MethodName(word(30).lowercase()), rnd.nextInt(100_000)) },
                count = 1 + rnd.nextInt(999), day = ReportDay("2026-12-%02d".format(1 + rnd.nextInt(28))),
            )
            assertEquals(r, ReportScrub.check(Report.encode(r)))
        }
    }
}
