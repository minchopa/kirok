package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.*
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.util.MonoResampler
import io.github.stopthinkingman.kirok.ui.settings.EngineCards
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ShortBuffer

class SttBudgetTest {
    @Test fun ratesAndCards() {
        val engines = SttEngineId.entries.filterNot { it == SttEngineId.AUTO || it == SttEngineId.ON_DEVICE }
        assertEquals(SttEngineId.AUTO, EngineCards.cards.keys.first())
        assertEquals(listOf(3200L,1667L,0L), engines.map { BudgetGuard(it.microsPerMinute).estimateMicros(60000) })
        for (id in engines) {
            val card = EngineCards.cards.getValue(id)
            assertTrue(card.line.contains(if (id.microsPerMinute == 0L) "$0" else Money.format(id.microsPerMinute * 60)))
            assertEquals(id.caps.maxVocabulary > 0, card.details.any { "1,000" in it })
            assertEquals(id, EngineRef.engineOf(id.key.replace("local", "br") + ":123"))
        }
    }

    @Test fun repriceAndRefund() = runBlocking {
        val store = BudgetLedgerTest.FakeStore()
        val ledger = BudgetLedger(store)
        ledger.confirm(1, "old", 60000, 3200, 1)
        assertTrue(ledger.reserve(2, 60000, 1, 1, 0) is BudgetDecision.Allowed)
        assertTrue(ledger.reserve(2, 60000, 1, 1, 3200) is BudgetDecision.Exceeded)
        ledger.reserve(2, 60000, 10000, 1, 1667)
        ledger.confirm(2, "mai:x", 60000, 1667, 1)
        ledger.adjust("mai:x", 1200)
        assertEquals(1200L, store.byInteraction("mai:x")?.costMicros)
        ledger.refund("mai:x")
        assertEquals(1, store.rows.size)
    }

    @Test fun resample() {
        for (rate in listOf(44100,48000)) {
            val converter = MonoResampler(rate, 2)
            val mono = mutableListOf<Short>()
            repeat(100) { converter.accept(ShortBuffer.wrap(ShortArray(rate / 50) { if (it % 2 == 0) 20 else 10 })) { mono.add(it) } }
            assertEquals(16000, mono.size)
            assertTrue(mono.all { it == 15.toShort() })
        }
    }
}
