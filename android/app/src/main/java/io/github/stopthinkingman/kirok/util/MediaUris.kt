package io.github.stopthinkingman.kirok.util

/**
 * The one canonical form for MediaStore audio URIs (V3_PLAUD_PLAN.md §5.4): `content://media/external/audio/media/<id>`,
 * the form v2 always stored. Volume-specific URIs (`content://media/external_primary/…`, `…/1234-abcd/…`) returned by
 * `ContentResolver.insert` or per-volume queries are mapped to it, so the same file never looks new. The volume is kept
 * separately in `recordings.volume`. Every place that stores or looks up a MediaStore URI goes through [canonical].
 */
object MediaUris {
    private val MEDIA = Regex("^content://media/([^/]+)/audio/media/(\\d+)(?:[/?#].*)?$")

    fun canonical(uri: String): String {
        val m = MEDIA.matchEntire(uri.trim()) ?: return uri
        return "content://media/external/audio/media/${m.groupValues[2]}"
    }

    fun isMediaStore(uri: String): Boolean = MEDIA.matches(uri.trim())

    /** Volume segment of a MediaStore URI ("external" for the canonical form), or null. */
    fun volumeOf(uri: String): String? = MEDIA.matchEntire(uri.trim())?.groupValues?.get(1)
}
