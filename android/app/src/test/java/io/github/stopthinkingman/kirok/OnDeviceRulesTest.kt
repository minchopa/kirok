package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.stt.EngineRef
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog
import io.github.stopthinkingman.kirok.ui.settings.EngineCards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceRulesTest {
    @Test
    fun engineIdPrefixAndCostRules() {
        val id = SttEngineId.ON_DEVICE
        assertEquals(0L, id.microsPerMinute)
        assertEquals(0, id.caps.maxVocabulary)
        assertNull(id.caps.maxAudioMs)
        assertTrue(id.caps.resumable)
        assertEquals(id, EngineRef.engineOf("dev:0b6f5e1c-2a3d-4e5f-9a8b-7c6d5e4f3a2b"))
        assertEquals(SttEngineId.GEMINI, EngineRef.engineOf("mai-not-a-prefix"))
        assertEquals(SttEngineId.MAI_2_5, EngineRef.engineOf("mai:123"))
        assertEquals(SttEngineId.LOCAL_COHERE, EngineRef.engineOf("br:123"))

        val s = AppSettings(sttEngine = id)
        // On-device needs no data-transfer consent and no API key.
        assertNull(s.transcribeNotReadyReason)
        assertEquals(0L, s.effectiveMicrosPerMinute(id))
        assertEquals(0L, s.sttBudget.microsPerMinute)
        assertEquals("무료(이 기기)", s.costLabel(1234))
        assertEquals(id, s.resolveEngine(60_000))
        assertTrue(s.sttOnDeviceModel.isEmpty())

        val card = EngineCards.cards.getValue(id)
        assertTrue(card.facts.contains("$0"))
        assertNotNull(card.target)
        assertEquals(SttEngineId.AUTO, EngineCards.cards.keys.first())
        assertFalse(card.target.contains("Google"))
    }

    @Test
    fun defaultModelIdComesFromBuiltInCatalogForCurrentFlavor() {
        val file = listOf("src/main/assets/stt-catalog.json", "app/src/main/assets/stt-catalog.json", "android/app/src/main/assets/stt-catalog.json")
            .map { java.io.File(it) }.firstOrNull { it.isFile }!!
        val catalog = SttCatalog.parse(file.readText())!!
        val id = catalog.defaultModelId(BuildConfig.FLAVOR)
        assertNotNull(id)
        assertNotNull(catalog.model(id!!))
        assertEquals(id, catalog.resolveModelId(AppSettings().sttOnDeviceModel, BuildConfig.FLAVOR))
    }
}
