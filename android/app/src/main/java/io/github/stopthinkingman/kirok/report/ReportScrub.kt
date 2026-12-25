package io.github.stopthinkingman.kirok.report

/**
 * The last look at a finished report, before it is stored and before it is sent. A hit means the collector is wrong, so the
 * whole report goes: taking out the part that was found would leave the way it came in.
 */
object ReportScrub {
    private val FORBIDDEN = listOf(
        "AIza", "ghp_", "github_pat_", "ya29.", "Bearer", "://", "@", "/storage", "/data/", "/sdcard", "content:", "file:", ".ts.net", "www.",
    )
    private val AUDIO_NAME = Regex("\\.(m4a|mp3|wav|amr|3gp|ogg)$")
    private val IP = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
    private val KEY = Regex("(?<![A-Za-z0-9_])sk-")
    private val DIGITS = Regex("[0-9]{7}")
    /** Some phones have a model number with seven digits in a row, such as 2201116SG. */
    private val MODEL_DIGITS = Regex("[0-9]{9}")

    /** The report in [text], or null when anything about it is not as it must be. */
    fun check(text: String): Report? {
        if (text.any { it.code !in 0x20..0x7E } || text.length > Report.MAX_BYTES) return null
        val r = runCatching { Report.decode(text) }.getOrNull() ?: return null
        val names = r.frames.flatMap { listOf(it.c.value, it.m.value) }
        return r.takeIf { names.none(::forbidden) && r.exceptions.all { clean(it.value) } && clean(r.device.maker) && clean(r.device.model) }
    }

    /** Names the compiler makes do contain seven digits in a row; other texts are checked for them by [check]. */
    private fun forbidden(s: String) =
        FORBIDDEN.any(s::contains) || AUDIO_NAME.containsMatchIn(s) || IP.containsMatchIn(s) || KEY.containsMatchIn(s)

    private fun clean(s: String) = !forbidden(s) && !DIGITS.containsMatchIn(s)

    fun clean(maker: DeviceMaker) = clean(maker.value)

    fun clean(model: DeviceModel) = !forbidden(model.value) && !MODEL_DIGITS.containsMatchIn(model.value)
}
