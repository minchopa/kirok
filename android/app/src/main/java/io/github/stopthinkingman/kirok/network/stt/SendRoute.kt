package io.github.stopthinkingman.kirok.network.stt

/** What a recording goes on with, by what was sent of it and what the settings name now. */
internal enum class SendRoute {
    /** Every answer is here: they are put together, and nothing is sent, whatever the settings say. */
    FINISH,
    /** It was sent to MAI and would go to another engine now: only when the user says so. */
    ASK,
    /** On to the engine of the settings. Between the services of MAI it is [SendRun] that asks. */
    GO;

    companion object {
        /**
         * [engine]: of the settings, null when none is ready. [cut]: the row names a request. [matching]: it waited for its
         * speakers. Only "처음부터 다시" ([SendStore.restart]) gives up a transcript that is here. When every answer came back
         * empty there is none: once told, the user may take another engine.
         */
        fun of(id: Long, store: SendStore, engine: SttEngineId?, cut: Boolean, matching: Boolean): SendRoute {
            val p = (store.peek(id) as? SendStore.Loaded.Found)?.progress
            val mai = engine == SttEngineId.MAI_2_5
            val unasked = cut || p?.sentTo != null
            return when {
                p != null && p.next == null && (p.heard || unasked || matching || mai) -> FINISH
                unasked && !mai -> ASK
                else -> GO
            }
        }
    }
}
