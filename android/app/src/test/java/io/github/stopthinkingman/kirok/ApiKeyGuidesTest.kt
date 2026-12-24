package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.MaiProvider
import io.github.stopthinkingman.kirok.ui.onboarding.KeyRules
import io.github.stopthinkingman.kirok.ui.settings.ApiKeyGuides
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiKeyGuidesTest {
    @Test
    fun listsEverySupportedExternalApiProviderAndNoUnsupportedOnes() {
        val ids = ApiKeyGuides.providers.map { it.id }
        assertEquals(listOf("gemini", "openrouter", "azure"), ids)
        val joined = ApiKeyGuides.providers.joinToString("\n") {
            listOf(it.id, it.name, it.subtitle, it.usage, it.url, it.steps.joinToString(" "), it.note.orEmpty()).joinToString(" ")
        }.lowercase()
        assertFalse(joined.contains("openai"))
        assertFalse(joined.contains("anthropic"))
        assertFalse(joined.contains("claude"))
        assertFalse(joined.contains("cohere"))
    }

    @Test
    fun everyProviderGuideHasValidOfficialUrlUsageAndSteps() {
        ApiKeyGuides.providers.forEach { guide ->
            assertTrue(guide.id, guide.name.isNotBlank())
            assertTrue(guide.id, guide.subtitle.isNotBlank())
            assertTrue(guide.id, guide.usage.startsWith("용도:"))
            assertTrue(guide.id, guide.url.startsWith("https://"))
            assertTrue(guide.id, guide.urlLabel.isNotBlank())
            assertTrue(guide.id, guide.buttonLabel.isNotBlank())
            assertTrue("${guide.id} steps", guide.steps.size >= 3)
            assertTrue(guide.id, guide.steps.all { it.isNotBlank() })
        }
        assertEquals(KeyRules.AI_STUDIO_URL, ApiKeyGuides.byId("gemini")?.url)
        assertEquals(ApiKeyGuides.OPENROUTER_KEYS_URL, ApiKeyGuides.byId("openrouter")?.url)
        assertEquals(ApiKeyGuides.AZURE_PORTAL_URL, ApiKeyGuides.byId("azure")?.url)
        assertNull(ApiKeyGuides.byId("openai"))
    }

    @Test
    fun everyMaiProviderMapsToItsGuideAndNoKeyNoteExplainsBridgeAndOnDevice() {
        MaiProvider.entries.forEach { provider ->
            val guide = ApiKeyGuides.forMaiProvider(provider)
            assertNotNull(guide)
            assertTrue(guide in ApiKeyGuides.providers)
        }
        assertEquals("openrouter", ApiKeyGuides.forMaiProvider(MaiProvider.OPENROUTER).id)
        assertEquals("azure", ApiKeyGuides.forMaiProvider(MaiProvider.AZURE).id)
        assertTrue(ApiKeyGuides.NO_KEY_NOTE.contains("이 기기에서 전사"))
        assertTrue(ApiKeyGuides.NO_KEY_NOTE.contains("Cohere Transcribe 2.0 Nano (PC 로컬)"))
        assertTrue(ApiKeyGuides.NO_KEY_NOTE.contains("PC 브리지"))
    }

    @Test
    fun localCohereGuideHasClearTitleStepsAndBridgeLink() {
        val g = ApiKeyGuides.localCohereGuide
        assertEquals("Cohere Transcribe 2.0 Nano (PC 로컬)", g.name)
        assertTrue(g.url.startsWith("https://github.com/minchopa/kirok/"))
        assertTrue(g.steps.size >= 3)
        assertTrue(g.steps.all { it.isNotBlank() })
        assertTrue(g.steps.joinToString(" ").contains("cohere-transcribe-2.0-nano"))
    }
}
