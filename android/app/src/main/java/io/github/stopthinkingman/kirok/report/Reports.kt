package io.github.stopthinkingman.kirok.report

import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** One run of the app, as its successor sees it. */
data class ProcessRun(val pid: Int, val startMs: Long, val versionCode: Int)

/** What the previous run left: itself, the process whose crash handler ran, and what native code was doing. */
data class PreviousRun(val run: ProcessRun, val caughtPid: Int?, val stage: ReportStage)

/**
 * Everything error reports keep on the phone: the directory [dir] (outside every backup) and whether anything may be written
 * to it. While reports are off nothing is written: each way in returns at its first line. Writing and turning off take the
 * same lock, so nothing arrives after the directory was cleared.
 */
class Reports(private val dir: File, private val builder: ReportBuilder, private val run: ProcessRun, private val now: () -> Long = System::currentTimeMillis) {
    private val lock = ReentrantLock()
    private val queue = ReportQueue(dir)
    private val stages = ArrayList<ReportStage>()
    private val marker get() = File(dir, "enabled")

    /**
     * The consent as this process knows it: null while reports are off, and another number each time they are turned on. What
     * was seen under one consent is not written under the next ([within]). [ReportConsent] keeps it together with the settings.
     */
    @Volatile var session: Int? = null
        private set
    private var sessions = 0
    /** The consent under which the previous run was read. */
    private var started: Int? = null

    val enabled get() = session != null

    /** A new error waits to be sent. Set where sending exists. */
    @Volatile var onError: () -> Unit = {}

    /** Before anything else in the process: takes over what the last run left and signs in. Only the marker decides here. */
    fun start(): PreviousRun? = locked {
        if (!hasMarker()) return@locked null
        session = ++sessions
        started = session
        val previous = readPrevious()
        signIn()
        previous
    }

    /** Throws when the phone does not let it happen; then reports are off. */
    fun turnOn() = locked {
        if (!enabled) {
            // Left from an earlier consent, when it could not be deleted: that is not covered by this one.
            if (!erase()) throw java.io.IOException("not deleted")
            dir.mkdirs()
            if (!marker.createNewFile()) throw java.io.IOException("no marker")
            session = ++sessions
        }
        signIn()
    }

    /** In memory and for the next start. All else may fail or be cut off after this, [erase] too. */
    fun turnOff() = locked {
        session = null
        // In a directory that cannot be written to the file stays, but not what it says.
        if (!marker.delete() && marker.exists()) runCatching { marker.writeText("off") }
        Unit
    }

    /** Deletes everything that was kept, once reports are off. False: not all of it could be. */
    fun erase(): Boolean = locked { !enabled && dir.deleteRecursively() }

    /** Until the process ends: nobody can say whether reports are on. The next start looks again; what waits stays for it. */
    fun pause() = locked {
        session = null
        // This run no longer notes its own crash, which must not look like one of native code to the next.
        File(dir, "proc").delete()
        Unit
    }

    fun hasMarker() = marker.isFile && marker.length() == 0L
    fun hasFiles() = dir.exists()

    /** What was seen in session [seen], written now: only if reports were not turned off since. */
    fun within(seen: Int, block: () -> Unit) = locked { if (session == seen) block() }

    private fun signIn() {
        val f = File(dir, "proc")
        // An older run's file would be taken for this one's.
        try { ReportQueue.writeWhole(f, "${run.pid} ${run.startMs} ${run.versionCode}") } catch (_: Exception) { f.delete() }
        File(dir, "caught").delete()
        writeStage()
    }

    private fun readPrevious(): PreviousRun? {
        val p = runCatching { File(dir, "proc").readText().split(' ') }.getOrNull()?.takeIf { it.size == 3 } ?: return null
        val old = ProcessRun(p[0].toIntOrNull() ?: return null, p[1].toLongOrNull() ?: return null, p[2].toIntOrNull() ?: return null)
        val caught = runCatching { File(dir, "caught").readText().toInt() }.getOrNull()
        val stage = runCatching { ReportStage.entries[File(dir, "stage").readBytes().single().toInt()] }.getOrDefault(ReportStage.IDLE)
        return PreviousRun(old, caught, stage)
    }

    fun error(domain: ReportDomain, code: ReportCode, httpStatus: Int?, error: Throwable?, model: ReportModel?) {
        if (!enabled) return
        val report = ReportPolicy.decide(domain, code, httpStatus, error, model) ?: return
        if (error != null && ofReporter(error)) return
        if (add(builder.error(domain, report, httpStatus, error, model)) && waitMs() != null) onError()
    }

    /** For work that is retried without end: reported once, when it failed [REPEATS] times in a row in a way that is reported. */
    fun repeated(key: String, domain: ReportDomain, code: ReportCode, httpStatus: Int?, error: Throwable?) {
        if (!enabled || ReportPolicy.decide(domain, code, httpStatus, error) == null) return
        val n = locked {
            if (!enabled) return
            val all = readRepeats()
            val n = (all.remove(key) ?: 0) + 1
            all[key] = n
            ReportQueue.writeWhole(repeats, all.entries.toList().takeLast(MAX_REPEATS).joinToString("\n") { "${it.key} ${it.value}" })
            n
        }
        if (n == REPEATS) error(domain, code, httpStatus, error, null)
    }

    /** The work under [key] succeeded, or ended for good. */
    fun settled(key: String) {
        if (!enabled) return
        locked {
            val all = readRepeats()
            if (enabled && all.remove(key) != null) ReportQueue.writeWhole(repeats, all.entries.joinToString("\n") { "${it.key} ${it.value}" })
        }
    }

    private val repeats get() = File(dir, "repeats")
    private fun readRepeats() = LinkedHashMap<String, Int>().also { m ->
        runCatching { repeats.readLines() }.getOrDefault(emptyList()).forEach { l -> l.split(' ').takeIf { it.size == 2 }?.let { m[it[0]] = it[1].toIntOrNull() ?: 0 } }
    }

    /** [end] of the run that [start] read: nothing once reports were turned off, not even when they are on again. */
    fun exit(end: ProcessEnd) = locked { if (enabled && session == started) add(builder.exit(end)) }

    /** On the thread that is about to die, with whatever memory is left. Gives up rather than wait for a stuck writer. */
    fun crash(error: Throwable) {
        if (!enabled || !lock.tryLock(CRASH_WAIT_MS, TimeUnit.MILLISECONDS)) return
        try {
            if (!enabled) return
            // First: a crash of Java must not look like one of native code to the next run, whatever fails below.
            File(dir, "caught").writeText(run.pid.toString())
            if (!ofReporter(error)) queue.add(builder.crash(error), now())
        } finally {
            lock.unlock()
        }
    }

    /** Until the returned function is called. Steps overlap and nest; the one begun last is shown. */
    fun begin(stage: ReportStage): () -> Unit {
        locked { stages += stage; if (enabled) writeStage() }
        return { locked { stages.remove(stage); if (enabled) writeStage() } }
    }

    private fun writeStage() { runCatching { File(dir, "stage").writeBytes(byteArrayOf((stages.lastOrNull() ?: ReportStage.IDLE).ordinal.toByte())) } }

    fun waiting(): List<Report> = locked { if (!enabled) emptyList() else queue.entries().mapNotNull { ReportScrub.check(it.file.readText()) } }

    fun clear() = locked { queue.clear(now()) }

    // ---- sending (ReportSender)

    /** The relay does not want reports of this version any more. */
    private fun stopped() = runCatching { File(dir, "stopped").readText().toInt() }.getOrNull() == run.versionCode

    /** The next report to send, exactly as [waiting] shows it. */
    fun next(): Report? = locked { if (!enabled || stopped()) null else queue.next(now()) }

    fun waitMs(): Long? = locked { if (!enabled || stopped()) null else queue.waitMs(now()) }

    fun done(report: Report) = locked { if (enabled) queue.done(report, now(), builder::newId) }

    fun failed(report: Report) = locked { if (enabled) queue.failed(report, now()) }

    fun stop() = locked {
        if (enabled) {
            queue.clear(now())
            ReportQueue.writeWhole(File(dir, "stopped"), run.versionCode.toString())
        }
    }

    private fun add(report: Report): Boolean = locked { enabled && queue.add(report, now()) }

    private fun ofReporter(error: Throwable) = error.stackTrace.firstOrNull()?.className?.startsWith(OWN) == true

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try { return block() } finally { lock.unlock() }
    }

    companion object {
        const val REPEATS = 5
        private const val MAX_REPEATS = 200
        private const val CRASH_WAIT_MS = 200L
        private const val OWN = ClassName.APP + "report."
    }
}
