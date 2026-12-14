package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.network.stt.SttEngineId.*
import org.junit.Assert.*
import org.junit.Test

class SttRouterTest {
    @Test fun boundaries() {
        for (ms in listOf(0L, 60_000L, 900_000L)) {
            assertEquals(GEMINI, SttRouter.resolve(ms, true, true, false))
            assertEquals(MAI_2_5, SttRouter.resolve(ms, true, true, true))
        }
        for (cost in listOf(false, true)) {
            for (ms in listOf(900_001L, 7_200_000L))
                assertEquals(MAI_2_5, SttRouter.resolve(ms, true, true, cost))
            assertEquals(GEMINI, SttRouter.resolve(7_200_001L, true, true, cost))
            for (ms in listOf(1L, 900_001L, 7_200_001L)) {
                assertEquals(GEMINI, SttRouter.resolve(ms, true, false, cost))
                assertEquals(MAI_2_5, SttRouter.resolve(ms, false, true, cost))
                assertNull(SttRouter.resolve(ms, false, false, cost))
            }
        }
    }

    @Test fun previewUsesSelectedProviderAndActualRate() {
        val s = AppSettings(sttEngine = AUTO, geminiApiKey = "test", openRouterKey = "test")
        assertEquals(3200L, s.sttBudget.estimateMicros(60_000))
        assertEquals(1667L, s.copy(sttPreferCost = true).sttBudget.estimateMicros(60_000))
        assertEquals(1667L * 16, s.sttBudget.estimateMicros(16 * 60_000))
        assertEquals(GEMINI, s.copy(maiProvider = MaiProvider.AZURE).resolveEngine(16 * 60_000))
    }
}
