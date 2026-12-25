package io.github.stopthinkingman.kirok.report

import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Makes a [Report] of an exception or of the way a process ended. Of an exception it takes the class names and the places in
 * the code. The text of an exception may hold a path, a server's answer or what was said, and is never read in this package
 * (ReportSourceTest).
 */
class ReportBuilder(private val app: ReportApp, private val device: ReportDevice, private val now: () -> Long = System::currentTimeMillis) {

    fun error(domain: ReportDomain, code: ReportCode, httpStatus: Int?, error: Throwable?, model: ReportModel?): Report =
        fit(base(ReportKind.ERROR, domain, code).copy(
            httpStatus = httpStatus?.takeIf { it in 100..599 && it !in 200..299 }, engineModel = model,
            exceptions = exceptions(error), frames = frames(error),
        ))

    fun crash(error: Throwable): Report =
        fit(base(ReportKind.CRASH, ReportDomain.CRASH, ReportCode.UNCAUGHT).copy(exceptions = exceptions(error), frames = frames(error)))

    fun exit(end: ProcessEnd): Report {
        val (kind, code) = if (end.anr) ReportKind.ANR to ReportCode.ANR else ReportKind.NATIVE_EXIT to ReportCode.NATIVE_EXIT
        return Report(
            reportId = newId(), kind = kind, app = app, device = device, domain = ReportDomain.CRASH, code = code,
            stage = end.stage, exit = ReportExit(end.reason, end.status.takeIf { it in -1..255 } ?: -1), day = day(end.timeMs),
        )
    }

    private fun base(kind: ReportKind, domain: ReportDomain, code: ReportCode) =
        Report(reportId = newId(), kind = kind, app = app, device = device, domain = domain, code = code, day = day(now()))

    fun newId() = ReportId(UUID.randomUUID().toString())

    private fun day(ms: Long) = ReportDay(Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC).toLocalDate().toString())

    /** The innermost cause first. Of a long chain the two innermost and the outermost. */
    private fun exceptions(error: Throwable?): List<ClassName> {
        val chain = error?.let(ReportPolicy::causes).orEmpty().asReversed()
        val kept = if (chain.size <= Report.MAX_EXCEPTIONS) chain else chain.take(Report.MAX_EXCEPTIONS - 1) + chain.last()
        return kept.map { ClassName.of(it.javaClass.name) }
    }

    /** Of the innermost cause, the first of [exceptions]: what is around it only says where it was caught. */
    private fun frames(error: Throwable?) =
        error?.let(ReportPolicy::causes).orEmpty().lastOrNull()?.stackTrace.orEmpty().take(Report.MAX_FRAMES).map(::frame)

    private fun frame(f: StackTraceElement): ReportFrame {
        val c = ClassName.of(f.className)
        val m = MethodName.of(f.methodName)
        if (c == ClassName.OTHER || m == MethodName.OTHER && f.methodName != MethodName.OTHER.value) return ReportFrame.OTHER
        return ReportFrame(c, m, f.lineNumber.takeIf { it in -2..99_999 } ?: 0)
    }

    companion object {
        /** Drops the outermost calls until the report fits, whatever its count grows to. */
        fun fit(r: Report): Report {
            var out = r
            while (out.frames.isNotEmpty() && Report.encode(out.copy(count = Report.MAX_COUNT)).length > Report.MAX_BYTES) {
                out = out.copy(frames = out.frames.dropLast(1))
            }
            return out
        }

        fun maker(raw: String?): DeviceMaker = raw.orEmpty().lowercase(java.util.Locale.ROOT)
            .let { s -> runCatching { DeviceMaker(s) }.getOrNull()?.takeIf(ReportScrub::clean) } ?: DeviceMaker("other")

        fun model(raw: String?): DeviceModel = raw.orEmpty()
            .let { s -> runCatching { DeviceModel(s) }.getOrNull()?.takeIf(ReportScrub::clean) } ?: DeviceModel("other")

        fun abi(raw: String?): ReportAbi? = ReportAbi.entries.find { it.wire == raw }

        /** What makes two reports the same error. The relay computes it again from the fields it received. */
        fun fingerprint(r: Report): String {
            val first = r.exceptions.firstOrNull()?.value ?: "-"
            val own = r.frames.filter { it.c.value.startsWith(ClassName.APP) }
            val text = when (r.kind) {
                // The place tells defects of a broad code apart.
                ReportKind.ERROR -> "e1|${r.domain.wire}|${r.code.wire}|${r.httpStatus ?: 0}|$first|${own.firstOrNull()?.let(::place) ?: "-"}"
                ReportKind.CRASH -> "c1|$first|" + own.ifEmpty { r.frames }.take(5).joinToString("|", transform = ::place)
                ReportKind.NATIVE_EXIT, ReportKind.ANR -> "x1|${r.kind.wire}|${r.stage!!.wire}|${r.app.versionCode}"
            }
            return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        }

        private fun place(f: ReportFrame) = "${numberless(f.c.value)}#${numberless(f.m.value)}"

        /** The compiler numbers its lambdas anew in every build. */
        private fun numberless(s: String) = s.replace(Regex("[0-9]+"), "#")
    }
}
