package io.github.stopthinkingman.kirok

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Rules about error reports that only the sources can show. */
class ReportSourceTest {
    private val token = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\n])*\"|'(?:\\\\.|[^'\\\\\n])'|/\\*[\\s\\S]*?\\*/|//[^\n]*")

    /** Without comments. */
    private val sources = File("src").walkTopDown()
        .filter { it.extension == "kt" && it.toPath().none { p -> p.toString().lowercase().let { n -> n.startsWith("test") || n.startsWith("androidtest") || n == "sharedtest" } } }
        .associate { key(it) to token.replace(it.readText()) { m -> if (m.value.startsWith("/")) "" else m.value } }
    /** Both editions have a file of the same name: those outside src/main carry the edition. */
    private fun key(f: File) = f.path.replace('\\', '/').let { p -> p.substringAfter("src/").substringBefore('/').let { if (it == "main") "" else "$it:" } + p.substringAfter("stopthinkingman/kirok/") }

    private val reporter = sources.filterKeys { it.startsWith("report/") }

    private fun places(what: Regex) = sources.flatMap { (f, s) -> s.lines().filter(what::containsMatchIn).map { "$f: ${it.trim()}" } }.sorted()

    @Test fun theSourcesAreRead() {
        assertTrue("${sources.size}", sources.size > 100)
        assertEquals(12, reporter.size) // the sending of the GitHub edition and its empty double are apart
        assertTrue("github:report/ReportSendWorker.kt" in sources && "play:report/ReportSending.kt" in sources)
        assertTrue("network/ReportCodes.kt" in sources)
    }

    @Test fun reportsAreTurnedOnInOnePlace() {
        assertEquals(listOf("data/prefs/SettingsRepository.kt: store.edit { it[K.ERROR_REPORT] = true; it[K.ERROR_REPORT_AT] = nowMs; it[K.ERROR_REPORT_VER] = version }"),
            places(Regex("""\bERROR_REPORT\s*]\s*=\s*true""")))
        assertEquals("on, off", 2, places(Regex("""\bERROR_REPORT\s*]\s*=[^=]""")).size)
        assertEquals(listOf("data/backup/BackupSettingsPolicy.kt", "data/prefs/SettingsRepository.kt"), files("\"error_report_enabled\""))
        assertEquals(listOf("report/ReportConsent.kt"), files("""\bturnErrorReportsOn\(""").filter { it != "data/prefs/SettingsRepository.kt" })
        // The files behind it: only the consent opens them.
        assertEquals(listOf("report/ReportConsent.kt"), files("""\.turnOn\(\)"""))
        // One function agrees, one button calls it, and that button stands in one piece with the text.
        val screen = "ui/report/ReportConsentScreen.kt"
        assertEquals(listOf(screen), files("""\breportConsent\.enable\b"""))
        assertEquals("its definition and the button", 2, Regex("""\bagreeToReports\(""").findAll(sources.getValue(screen)).count())
        assertTrue(Regex("""fun ReportConsentButton\([^)]*\) -> Unit\) \{\s*val context = \S+\s*Text\(ReportConsentText\.AGREE,[^\n]*\n\s*GtButton\(ReportConsentText\.TURN_ON, \{ agreeToReports\(context\); onAgreed\(\) }""").containsMatchIn(sources.getValue(screen)))
        val buttons = files("""\bReportConsentButton\b""")
        assertEquals(listOf("ui/onboarding/OnboardingScreen.kt", screen), buttons)
        for (f in buttons) assertTrue(f, "ReportConsentDetails()" in sources.getValue(f))
        // The step of the start and the row of the settings are only there where reports can be sent.
        assertTrue(Regex("""if \((?:[\w.]+\.)?ReportSending\.offered\) (?:[\w.]+\.)?ReportSettings\(""").containsMatchIn(sources.getValue("ui/settings/SettingsScreen.kt")))
        assertTrue("OnboardingStep.shown(ReportSending.offered)" in sources.getValue("ui/onboarding/OnboardingScreen.kt"))
    }

    private fun files(what: String) = sources.filterValues { Regex(what).containsMatchIn(it) }.keys.sorted()

    @Test fun oneClassKnowsTheAddress() {
        assertEquals(listOf("github:report/ReportSendWorker.kt"), files("""\bERROR_REPORT_URL\b"""))
        val gradle = File("build.gradle.kts").readText()
        // Not a field of the build type: Play's release and "perf", made from it, would get it too.
        assertEquals(listOf("""buildConfigField("String", "ERROR_REPORT_URL", "\"\"")""", """it.buildConfigFields.put("ERROR_REPORT_URL", com.android.build.api.variant.BuildConfigField("String", "\"${'$'}address\"", null))"""),
            gradle.lines().map { it.trim() }.filter { "\"ERROR_REPORT_URL\"" in it })
        assertTrue("""
            |    for ((buildType, address) in mapOf("release" to reportRelay, "perf" to reportStaging)) {
            |        onVariants(selector().withFlavor("distribution" to "github").withBuildType(buildType)) {
            |            it.buildConfigFields.put(""".trimMargin() in gradle)
        // The release takes no address from outside; the one of the tests has to be asked for. What the packages hold: scripts/check-report-address.py.
        assertEquals("this version has no relay", listOf("""val reportRelay = """""), gradle.lines().filter { it.startsWith("val reportRelay") })
        assertEquals(listOf(
            """val reportStaging = "https://kirok-report-staging.minchopa.workers.dev/v1/report".takeIf { findProperty("kirok.reportStaging") == "true" }.orEmpty()""",
        ), gradle.lines().filter { "workers.dev" in it })
        assertEquals("said once, used once", listOf(2, 2), listOf("reportRelay", "reportStaging").map { Regex("(?<!kirok\\.)\\b$it\\b").findAll(gradle).count() })
        assertFalse("reportStaging" in File("../gradle.properties").readText())
        // A release with an address in it is not finished.
        assertEquals(listOf(""""${'$'}ROOT/scripts/check-report-address.py" none "${'$'}OUT"/kirok-*.apk"""),
            File("../../scripts/build-github-apks.sh").readLines().filter { "check-report-address" in it })
        assertTrue(Regex("""create\("play"\)[\s\S]*?"ENABLE_ERROR_REPORT", "false"""").containsMatchIn(gradle))
        assertEquals("the edition that is tested has none", "", BuildConfig.ERROR_REPORT_URL)
        // The double of Play does nothing at all.
        val double = sources.getValue("play:report/ReportSending.kt")
        assertTrue("const val offered = false" in double); assertFalse(Regex("WorkManager|OkHttp|https?:|Worker").containsMatchIn(double))
    }

    /** What an exception, a server or the system wrote is not even looked at. */
    @Test fun theReporterReadsNoTexts() {
        val texts = Regex("""\bmessageKo\b|\.message\b|localizedMessage|stackTraceToString|printStackTrace|suppressed|stateReason|\.description\b|traceInputStream|\.body\b|getStackTraceString|DEVICE_NAME|\.fileName\b|ANDROID_ID""", RegexOption.IGNORE_CASE)
        for ((f, s) in reporter) assertEquals(f, null, texts.find(s)?.value)
        // Exceptions are not made into texts either, and no caller can hand one over.
        val api = reporter.getValue("report/ErrorReporter.kt") + reporter.getValue("report/Reports.kt").substringBefore("fun repeated")
        for (fn in listOf("report", "reportRepeated", "error")) {
            val args = Regex("""fun $fn\(([^)]*)\)""").find(api)!!.groupValues[1]
            assertTrue("$fn($args)", "String" !in args && "Any" !in args)
        }
    }

    /** The arguments of each call of [name], strings skipped. */
    private fun calls(source: String, name: String): List<String> = Regex("""(?<!class )\b$name\(""").findAll(source).map { m ->
        var depth = 1; var i = m.range.last + 1; val out = StringBuilder()
        while (depth > 0) {
            if (source[i] == '"') { i++; while (source[i] != '"') { if (source[i] == '\\') i++; i++ }; out.append("\"\"") }
            else { if (source[i] == '(') depth++; if (source[i] == ')') depth--; if (depth > 0) out.append(source[i]) }
            i++
        }
        out.toString()
    }.toList()

    @Test fun everyEngineExceptionHasACode() {
        val without = sources.mapValues { (_, s) -> calls(s, "EngineException").count { "reportCode" !in it } }.filterValues { it > 0 }
        assertEquals(emptyMap<String, Int>(), without)
        val all = sources.values.sumOf { calls(it, "EngineException").size }
        assertTrue("$all", all > 45)
        // Whoever catches something and throws an EngineException instead passes on what it was.
        for (f in listOf("network/stt/ondevice/OnDeviceEngine.kt", "network/stt/BridgeLocalSttClient.kt", "network/stt/AudioPreparer.kt", "network/stt/MaiTranscribeClient.kt", "network/stt/SplitAudio.kt", "network/stt/SendRun.kt", "network/stt/Senders.kt"))
            for (block in Regex("""catch \((\w+): (?:IOException|Exception|AudioDecodeException)\) \{([\s\S]*?)}\s*(?:catch|finally|\n)""").findAll(sources.getValue(f)))
                for (args in calls(block.groupValues[2], "EngineException")) assertTrue("$f: $args", "cause = ${block.groupValues[1]}" in args)
    }

    /** Where a failure is final (the table of the M1 report). Another place has to be thought about, and added here. */
    @Test fun theCallSites() {
        val sites = sources.filterKeys { !it.startsWith("report/") }
            .mapValues { (_, s) -> Regex("""ErrorReporter\.report(?:Repeated)?\(""").findAll(s).count() }.filterValues { it > 0 }
        assertEquals(mapOf(
            "KirokApp.kt" to 1, "worker/TranscribeWorker.kt" to 1, "worker/SummarizeWorker.kt" to 2, "worker/BackupWorker.kt" to 1,
            "worker/DriveBackupWorker.kt" to 2, "worker/Separation.kt" to 1, "network/stt/PieceSpeakers.kt" to 1, "network/stt/ondevice/DiarizeStep.kt" to 2,
            "network/stt/ondevice/PostDiarizer.kt" to 1, "network/stt/ondevice/SttModelManager.kt" to 1, "voice/VoiceDiag.kt" to 1,
            "ui/detail/DetailViewModel.kt" to 3, "ui/ask/CrossAskScreen.kt" to 1, "github:ui/Updates.kt" to 2,
        ).toSortedMap(), sites.toSortedMap())
        assertEquals("one for each end of a transcription, and its definition", 5, Regex("""\breportFailure\(""").findAll(sources.getValue("worker/TranscribeWorker.kt")).count())
        assertTrue("whether the recording is still there", "if (TranscribeQueue.isFailure(e, g.recordings.get(id))) reportFailure(engine, s, e)" in sources.getValue("worker/TranscribeWorker.kt"))
    }

    /** Native code that works for the pieces of a recording is named like the rest, or its crash would look like an idle one. */
    @Test fun thePiecesHaveTheirStage() {
        val split = sources.getValue("network/stt/SplitAudio.kt")
        assertEquals(2, Regex("""during\(ReportStage\.AUDIO_DECODE\) \{ preparer\.(?:decode|encode)\(""").findAll(split).count())
        assertTrue("preparer::" !in split)
        assertTrue(Regex("""during\(ReportStage\.AUDIO_DECODE\) \{ AudioStreamDecoder\(context\)\.decodeFast""").containsMatchIn(sources.getValue("worker/Separation.kt")))
    }

    @Test fun theCrashHandlerComesFirst() {
        val on = sources.getValue("KirokApp.kt").substringAfter("override fun onCreate() {").lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(listOf("super.onCreate()", "val previousRun = ErrorReporter.install(this)", "graph = AppGraph(this)"), on.take(3))
    }

    @Test fun waitingReportsAreInNoBackup() {
        val backup = sources.filterKeys { it.startsWith("data/backup/") || it.startsWith("network/bridge/Backup") }
        assertTrue(backup.size > 8)
        for ((f, s) in backup) assertTrue(f, !Regex("noBackupFilesDir|\"reports|kirok\\.report\\.(?!ReportCode\\b)").containsMatchIn(s))
        assertTrue("noBackupFilesDir" in reporter.getValue("report/ErrorReporter.kt"))
    }
}
