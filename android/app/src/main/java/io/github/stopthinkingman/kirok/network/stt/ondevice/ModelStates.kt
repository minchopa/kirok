package io.github.stopthinkingman.kirok.network.stt.ondevice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What the screens say about each model. "받는 중" must end with the download, whoever ends it: the user (nothing is
 * there), or the system, which starts the same work again later (it waits). A download that is being stopped still
 * reports progress for a while; after a cancel that changes nothing any more.
 */
class ModelStates {
    private val all = MutableStateFlow<Map<String, ModelState>>(emptyMap())
    val flow: StateFlow<Map<String, ModelState>> = all
    private val cancelled = HashSet<String>()

    operator fun get(id: String): ModelState? = all.value[id]

    @Synchronized fun set(id: String, state: ModelState) { all.value += id to state }

    /** Asked for (again). */
    @Synchronized fun queued(id: String) { cancelled -= id; set(id, ModelState.Queued) }

    /** The user does not want it (any more). */
    @Synchronized fun cancel(id: String) { cancelled += id; set(id, ModelState.Absent) }

    /** From the running download. */
    @Synchronized fun progress(id: String, state: ModelState) { if (id !in cancelled) set(id, state) }

    /** The download was stopped before its end. */
    @Synchronized fun stopped(id: String) { set(id, if (id in cancelled) ModelState.Absent else ModelState.Queued) }
}
