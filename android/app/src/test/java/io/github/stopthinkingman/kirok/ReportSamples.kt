package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.report.*
import java.io.File
import java.util.concurrent.Executor

/** Made-up phones, errors and texts that must never be found in a report. Built from pieces: the publish check reads the sources. */
object ReportSamples {
    const val NOW = 1_798_000_000_000L // 2026-12-23 UTC
    /** Of the build that is tested. */
    val VERSION = BuildConfig.VERSION_CODE
    val app = ReportApp(VersionName(BuildConfig.VERSION_NAME.substringBefore('-')), VERSION, ReportFlavor.GITHUB, BuildId("0123abc"))
    val device = ReportDevice(36, ReportAbi.ARM64, DeviceMaker("samsung"), DeviceModel("SM-X000"))
    val run = ProcessRun(4321, NOW - 60_000, VERSION)

    fun builder(now: () -> Long = { NOW }) = ReportBuilder(app, device, now)
    fun reports(dir: File, run: ProcessRun = this.run, now: () -> Long = { NOW }) = Reports(dir, builder(now), run, now)

    val canaries = listOf(
        "안녕하세요 표식 문장입니다", "홍길동표식", "canary-search-word",
        "AI" + "zaSyCANARY0123456789", "s" + "k-canary0123456789", "gh" + "p_canary0123456789", "ya" + "29.canary0123",
        "/storage/emulated/0/Recordings/canary-call.m" + "4a", "/data/user/0/canary", "content://media/external/audio/canary",
        "canary" + "@" + "example.com", "010-1234-5678", "01012345678", "canary-host.tail0000.ts" + ".net", "192.168.77.31",
    )

    /** An exception whose every text is a canary: message, cause, suppressed, and what a server answered. */
    fun poisoned(make: (String, Throwable) -> Throwable = { m, c -> IllegalStateException(m, c) }): Throwable {
        val all = canaries.joinToString(" | ")
        return make(all, IllegalArgumentException("cause $all")).apply { addSuppressed(RuntimeException("suppressed $all")) }
    }

    /** Runs [block] with [reports] behind the app's reporter, on this thread. */
    fun <T> installed(reports: Reports?, block: () -> T): T {
        val old = ErrorReporter.executor
        ErrorReporter.reports = reports
        ErrorReporter.executor = Executor { it.run() }
        try { return block() } finally { ErrorReporter.reports = null; ErrorReporter.executor = old }
    }
}
