package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.ui.settings.EngineCards
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class EngineDefaultsTest {
    @Test fun legacyAndConsent() {
        val s = AppSettings(consentGiven = true, geminiApiKey = "test")
        assertEquals(SttEngineId.GEMINI, s.sttEngine)
        assertEquals(3200L, s.sttBudget.microsPerMinute)
        assertNull(s.transcribeNotReadyReason)
        listOf("files/a", "interaction-17").forEach { assertEquals(SttEngineId.GEMINI, EngineRef.engineOf(it)) }
        val mai = s.copy(sttEngine = SttEngineId.MAI_2_5, openRouterKey = "test")
        assertNotNull(mai.transcribeNotReadyReason)
        assertNull(mai.copy(consentedEngines = setOf("mai")).transcribeNotReadyReason)
        assertEquals(MaiProvider.OPENROUTER, mai.maiProvider)
        val azure = mai.copy(consentedEngines = setOf("mai"), maiProvider = MaiProvider.AZURE, azureSpeechKey = "test")
        val host = "speech.cognitiveservices.azure.com"
        for (bad in listOf("http://$host", "https://$host.evil", "https://$host@evil", "https://$host/path"))
            assertNotNull(azure.copy(azureEndpoint = bad).transcribeNotReadyReason)
        assertNull(azure.copy(azureEndpoint = "https://$host").transcribeNotReadyReason)
    }

    @Test fun bridgeNeedsCapability() {
        val s = AppSettings(consentGiven = true, sttEngine = SttEngineId.LOCAL_COHERE, consentedEngines = setOf("local"),
            bridgeUrl = "https://example.invalid", bridgeToken = "test")
        assertEquals(LOCAL_DISABLED, s.transcribeNotReadyReason)
        val caps = BridgeClient.parseCapabilities(Json.parseToJsonElement("""{"transcribe":true,"transcribe_model":"CohereLabs/cohere-transcribe-2.0-nano"}"""))
        assertNull(s.copy(bridgeCapabilities = caps).transcribeNotReadyReason)
        assertEquals("CohereLabs/cohere-transcribe-2.0-nano", caps.transcribeEngine)
        assertEquals("Cohere Transcribe 2.0 Nano", EngineCards.localModelLabel(caps.transcribeEngine))
        assertEquals("Cohere Transcribe 2.0 Nano", EngineCards.localModelLabel("cohere-transcribe-2.0-nano"))
        assertEquals("Cohere Transcribe 2.0 Nano", EngineCards.localModelLabel(null))
        assertEquals("custom-stt", EngineCards.localModelLabel("custom-stt"))
        assertEquals("Cohere Transcribe 2.0 Nano (PC 로컬)", EngineCards.cards.getValue(SttEngineId.LOCAL_COHERE).title)
    }
}
