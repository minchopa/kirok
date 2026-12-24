package io.github.stopthinkingman.kirok.worker

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one notification of a worker that transcribes and separates speakers at the same time. Each side reports what it is
 * doing and the text is made from both, so neither overwrites the other's and the end of one brings the other's back.
 */
internal class RunNotice(private val show: suspend (Notice) -> Boolean) {
    /** [media]: the phone itself works on audio; [data]: something is sent or received. */
    data class Notice(val title: String, val text: String, val media: Boolean, val data: Boolean)

    private class Line(val title: String, val name: String, val media: Boolean)

    private val lock = Mutex()
    private var transcribing: Line? = null
    private var separating: Line? = null
    private var up = false

    /** False: the service was refused and none of this worker is up. */
    suspend fun transcribing(name: String, onDevice: Boolean): Boolean = set { transcribing = Line("녹음 전사 중", name, onDevice) }
    /** The words are there, only the speakers are missing. */
    suspend fun matching(name: String): Boolean = set { transcribing = Line("전사 완료 · 화자 맞추는 중", name, true) }
    suspend fun waiting(count: Int): Boolean = set { transcribing = Line("녹음 전사 대기 중", "${TranscribePass.WAITS}${if (count > 1) " ($count)" else ""}", true) }
    suspend fun separating(title: String, name: String): Boolean = set { separating = Line(title, name, true) }

    suspend fun transcribed() { if (transcribing != null) set { transcribing = null } }
    suspend fun separated() { if (separating != null) set { separating = null } }

    private suspend fun set(change: () -> Unit): Boolean = lock.withLock {
        change()
        val now = of(transcribing, separating) ?: return@withLock up
        // Another service type may be refused from the background; the service of this very worker still counts.
        if (show(now)) up = true
        up
    }

    private fun of(t: Line?, s: Line?): Notice? = when {
        t != null && s != null -> Notice("${t.title} · 화자 분리도 진행 중", t.name, media = true, data = !t.media)
        t != null -> Notice(t.title, t.name, t.media, !t.media)
        s != null -> Notice(s.title, s.name, media = true, data = false)
        else -> null
    }
}
