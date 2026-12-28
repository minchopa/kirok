package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.bridge.AskRequest
import io.github.stopthinkingman.kirok.network.bridge.AskSourceWire
import io.github.stopthinkingman.kirok.ui.ask.AskProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class AskProviderTest {
    @Test fun selectionKeepsFallbackOrderForSingleAndCrossAsk() {
        val json = Json { encodeDefaults = true }
        val order = listOf("codex", "agy", "claude")
        assertEquals(AskRequest("q", "text").provider, AskProvider.AUTO.wire)
        assertEquals(listOf("자동", "Antigravity(Gemini)", "Claude", "Codex"), AskProvider.entries.map { it.label })
        for ((choice, wire) in AskProvider.entries.zip(listOf("", "agy", "claude", "codex"))) {
            for (sources in listOf(null, listOf(AskSourceWire("r1", "title")))) {
                val req = AskRequest("q", if (sources == null) "text" else "", sources = sources,
                    provider = choice.wire, fallbackOrder = order)
                val body = json.encodeToJsonElement(AskRequest.serializer(), req).jsonObject
                assertEquals(wire, body.getValue("provider").jsonPrimitive.content)
                assertEquals(order, json.decodeFromJsonElement(AskRequest.serializer(), body).fallbackOrder)
            }
        }
    }
}
