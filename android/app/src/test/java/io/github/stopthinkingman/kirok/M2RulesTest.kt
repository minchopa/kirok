package io.github.stopthinkingman.kirok

import android.os.BatteryManager
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog
import io.github.stopthinkingman.kirok.util.BatteryState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class M2RulesTest {
    @Test fun chargingStatuses() {
        assertTrue(BatteryState.isChargingStatus(BatteryManager.BATTERY_STATUS_CHARGING, 0))
        assertTrue(BatteryState.isChargingStatus(BatteryManager.BATTERY_STATUS_FULL, 0))
        assertFalse(BatteryState.isChargingStatus(BatteryManager.BATTERY_STATUS_DISCHARGING, 0))
        assertFalse(BatteryState.isChargingStatus(BatteryManager.BATTERY_STATUS_NOT_CHARGING, 0))
        assertFalse(BatteryState.isChargingStatus(BatteryManager.BATTERY_STATUS_UNKNOWN, 0))
    }

    /** Onboarding "다음" must not stay disabled after choosing the free on-device engine (no transfer consent). */
    @Test fun onDeviceEngineNeedsNoTransferConsent() {
        val s = io.github.stopthinkingman.kirok.data.prefs.AppSettings(consentGiven = true)
        assertTrue(s.engineConsented(io.github.stopthinkingman.kirok.network.stt.SttEngineId.ON_DEVICE))
        assertTrue(s.engineConsented(io.github.stopthinkingman.kirok.network.stt.SttEngineId.GEMINI))
        assertFalse(s.engineConsented(io.github.stopthinkingman.kirok.network.stt.SttEngineId.MAI_2_5))
        assertFalse(s.engineConsented(io.github.stopthinkingman.kirok.network.stt.SttEngineId.LOCAL_COHERE))
    }

    @Test fun particleAndRecommendedFlavorDefault() {
        assertEquals("과", io.github.stopthinkingman.kirok.ui.detail.waGwa("화자 1"))
        assertEquals("와", io.github.stopthinkingman.kirok.ui.detail.waGwa("화자 2"))
        assertEquals("과", io.github.stopthinkingman.kirok.ui.detail.waGwa("홍길동"))
        assertEquals("와", io.github.stopthinkingman.kirok.ui.detail.waGwa("김철수"))
        val file = listOf("src/main/assets/stt-catalog.json", "app/src/main/assets/stt-catalog.json", "android/app/src/main/assets/stt-catalog.json")
            .map { java.io.File(it) }.first { it.isFile }
        val c = SttCatalog.parse(file.readText())!!
        assertTrue(c.isDefaultModel("sense-voice-2024-07-17", "github"))
        assertTrue(c.isDefaultModel("nemotron-3.5-asr-streaming-0.6b", "play"))
        assertFalse(c.isDefaultModel("nemotron-3.5-asr-streaming-0.6b", "github"))
        assertFalse(c.isDefaultModel("sense-voice-2024-07-17", "play"))
    }

    @Test fun hiddenFlavorModelFallsBackToFlavorDefault() {
        val file = listOf("src/main/assets/stt-catalog.json", "app/src/main/assets/stt-catalog.json", "android/app/src/main/assets/stt-catalog.json")
            .map { java.io.File(it) }.first { it.isFile }
        val c = SttCatalog.parse(file.readText())!!
        assertEquals("sense-voice-2024-07-17", c.resolveModelId("", "github"))
        assertEquals("nemotron-3.5-asr-streaming-0.6b", c.resolveModelId("", "play"))
        assertEquals("sense-voice-2024-07-17", c.resolveModelId("sense-voice-2024-07-17", "github"))
        assertEquals("nemotron-3.5-asr-streaming-0.6b", c.resolveModelId("sense-voice-2024-07-17", "play"))
        assertEquals("Apache-2.0 (Hugging Face model card) · MIT (openai/whisper upstream)", c.model("whisper-tiny")!!.license)
        assertEquals(listOf("sense-voice-2024-07-17", "whisper-tiny", "whisper-large-v3-turbo", "nemotron-3.5-asr-streaming-0.6b", "tinyasr-ko"),
            c.visibleModels("github").filter { it.korean }.map { it.id })
        assertTrue(c.model("whisper-large-v3-turbo")!!.slowWarning)
        assertTrue(c.model("nemotron-3.5-asr-streaming-0.6b")!!.slowWarning)
        assertEquals(0.19, c.model("sense-voice-2024-07-17")!!.estimatedRtf!!, 0.001)
    }
}
