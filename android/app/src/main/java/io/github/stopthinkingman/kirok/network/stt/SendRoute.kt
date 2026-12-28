package io.github.stopthinkingman.kirok.network.stt

/** What a recording goes on with, by what was sent of it and what the settings name now. */
internal enum class SendRoute {
    /** What was sent is answered or being worked on: that is put together or fetched, and nothing is sent, whatever the settings say. */
    FINISH,
    /** It was sent to one engine and would go to another now: only when the user says so. */
    ASK,
    /** On to the engine of the settings. Between the services of MAI it is [SendRun] that asks. */
    GO;

    /** [engine]: the one to go on with. */
    data class Way(val route: SendRoute, val engine: SttEngineId?)

    companion object {
        /**
         * [engine]: of the settings, null when none is ready. [cut]: the engine of the request that the row names. [matching]: it
         * waited for its speakers. Only "처음부터 다시" ([SendStore.restart]) gives up a transcript that is here. When every answer
         * came back empty there is none: once told, the user may take another engine.
         */
        fun of(id: Long, store: SendStore, engine: SttEngineId?, cut: SttEngineId?, matching: Boolean): Way {
            // The engine of the settings first: with two transcripts here it is the one that was asked for.
            val logs = SendStore.ENGINES.sortedByDescending { it == engine }.mapNotNull { e -> store.progress(id, e)?.let { e to it } }
            logs.firstOrNull { (e, p) -> p.accepted || p.next == null && (p.heard || cut == e || p.sentTo != null || matching || e == engine) }
                ?.let { return Way(FINISH, it.first) }
            val other = cut?.takeIf { it != engine } ?: logs.firstOrNull { (e, p) -> e != engine && p.sentTo != null }?.first
            return if (other != null) Way(ASK, other) else Way(GO, engine)
        }
    }
}
