package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.gemini.RemoteFile
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.ModelCatalog
import io.github.stopthinkingman.kirok.network.stt.ModelCatalogClient
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ModelCatalogTest {

    private val sampleCatalogJson = """
        {
          "schemaVersion": 1,
          "gemini": {
            "defaultModel": "gemini-transcribe-2",
            "models": [
              {
                "id": "gemini-transcribe-1",
                "label": "Gemini Transcribe 1",
                "microsPerMinute": 3200,
                "diarizeMaxMs": 900000,
                "maxAudioMs": null,
                "minAppVersion": 1
              },
              {
                "id": "gemini-transcribe-2",
                "label": "Gemini Transcribe 2",
                "microsPerMinute": 2500,
                "diarizeMaxMs": 3600000,
                "maxAudioMs": null,
                "minAppVersion": 9
              },
              {
                "id": "gemini-transcribe-3",
                "label": "Gemini Transcribe 3",
                "microsPerMinute": 4000,
                "diarizeMaxMs": null,
                "maxAudioMs": null,
                "minAppVersion": 999
              }
            ]
          },
          "mai": {
            "defaultModel": "mai-transcribe-3",
            "models": [
              {
                "id": "mai-transcribe-3",
                "label": "MAI-Transcribe 3",
                "openRouterId": "microsoft/mai-transcribe-3",
                "azureModel": "MAI-Transcribe-3",
                "microsPerMinute": 1200,
                "diarizeMaxMs": 10800000,
                "maxAudioMs": 10800000,
                "minAppVersion": 9
              }
            ]
          }
        }
    """.trimIndent()

    @Test fun parseFiltersByMinAppVersionAndResolvesDefault() {
        val v9 = ModelCatalog.parse(sampleCatalogJson, appVersion = 9)!!
        assertEquals("gemini-transcribe-2", v9.defaultGemini().id)
        assertEquals(2, v9.gemini.models.size) // v3 (minAppVersion=999) filtered out
        assertEquals(2500L, v9.defaultGemini().microsPerMinute)
        assertEquals(3_600_000L, v9.defaultGemini().diarizeMaxMs)
        assertEquals("mai-transcribe-3", v9.defaultMai().id)
        assertEquals("microsoft/mai-transcribe-3", v9.defaultMai().openRouterId)

        // Old app (version 5) cannot use gemini-transcribe-2 or mai-transcribe-3 → falls back safely
        val v5 = ModelCatalog.parse(sampleCatalogJson, appVersion = 5)!!
        assertEquals("gemini-transcribe-1", v5.defaultGemini().id)
        assertEquals("mai-transcribe-2.5", v5.defaultMai().id)
    }

    @Test fun parseRejectsUnsupportedSchemaAndInvalidPayloads() {
        assertNull(ModelCatalog.parse("", 10))
        assertNull(ModelCatalog.parse("{not-json", 10))
        assertNull(ModelCatalog.parse("""{"schemaVersion": 2}""", 10))
        assertNull(ModelCatalog.parse("""{"schemaVersion": 0}""", 10))

        // Invalid model ID is filtered out and falls back to built-in
        val badId = """
            {
              "schemaVersion": 1,
              "gemini": {
                "defaultModel": "bad model id!",
                "models": [{"id": "bad model id!", "microsPerMinute": 1000}]
              },
              "mai": {
                "defaultModel": "mai-transcribe-2.5",
                "models": [{"id": "mai-transcribe-2.5", "microsPerMinute": -5}]
              }
            }
        """.trimIndent()
        val parsed = ModelCatalog.parse(badId, 10)!!
        assertEquals("gemini-transcribe-1", parsed.defaultGemini().id)
        assertEquals("mai-transcribe-2.5", parsed.defaultMai().id)
        assertEquals(1667L, parsed.defaultMai().microsPerMinute)
    }

    @Test fun overridesResolveCatalogEntriesAndCustomIds() {
        val cat = ModelCatalog.parse(sampleCatalogJson, appVersion = 9)!!
        // Empty override → catalog default
        assertEquals("gemini-transcribe-2", cat.resolveGemini("").id)
        // Known catalog ID → preserves its metadata
        val v1 = cat.resolveGemini("gemini-transcribe-1")
        assertEquals("gemini-transcribe-1", v1.id)
        assertEquals(3200L, v1.microsPerMinute)
        assertEquals(900_000L, v1.diarizeMaxMs)
        // Unknown preview ID → uses custom ID with default metadata
        val preview = cat.resolveGemini("  gemini-transcribe-2-exp  ")
        assertEquals("gemini-transcribe-2-exp", preview.id)
        assertEquals(2500L, preview.microsPerMinute)
        // Invalid ID → falls back to default
        assertEquals("gemini-transcribe-2", cat.resolveGemini("bad id with spaces").id)

        // MAI override matching openRouterId resolves full catalog spec
        val maiByRouter = cat.resolveMai("microsoft/mai-transcribe-3")
        assertEquals("mai-transcribe-3", maiByRouter.id)
        assertEquals("MAI-Transcribe-3", maiByRouter.azureModel)
        // MAI custom ID sets both openRouterId and azureModel
        val maiCustom = cat.resolveMai("custom/mai-4")
        assertEquals("custom/mai-4", maiCustom.openRouterId)
        assertEquals("custom/mai-4", maiCustom.azureModel)
    }

    @Test fun appSettingsUsesCatalogForBudgetAndRouting() {
        val s = AppSettings(
            consentGiven = true,
            sttEngine = SttEngineId.AUTO,
            geminiApiKey = "g-key",
            openRouterKey = "or-key",
            modelCatalogJson = sampleCatalogJson,
        )
        assertEquals("gemini-transcribe-2", s.resolvedGeminiModel.id)
        assertEquals(2500L, s.effectiveMicrosPerMinute(SttEngineId.GEMINI))
        assertEquals(1200L, s.effectiveMicrosPerMinute(SttEngineId.MAI_2_5))
        // 30-minute recording: normally > 15m goes to MAI, but gemini-transcribe-2 has 60m diarization!
        assertEquals(SttEngineId.GEMINI, s.resolveEngine(30L * 60 * 1000))
        // 90-minute recording (> 60m Gemini diarization, <= 3h MAI limit) → MAI
        assertEquals(SttEngineId.MAI_2_5, s.resolveEngine(90L * 60 * 1000))
        // Budget reflects updated rate
        assertEquals(2500L, s.copy(sttEngine = SttEngineId.GEMINI).sttBudget.microsPerMinute)
    }

    @Test fun geminiClientUsesCustomModelAndDiarizeMaxMs() {
        val client = GeminiTranscribeClient(
            http = OkHttpClient(),
            apiKey = { "test-key" },
            model = "gemini-transcribe-2-preview",
        )
        val req = client.buildInteractionRequest(
            file = RemoteFile("files/1", "https://example.invalid/files/1", "audio/mp4", "ACTIVE"),
            mimeType = "audio/mp4",
            options = TranscriptionOptions(durationMs = 30L * 60 * 1000, diarizeMaxMs = 60L * 60 * 1000),
            format = io.github.stopthinkingman.kirok.network.gemini.RequestFormat.REQ_NESTED,
        )
        assertEquals("gemini-transcribe-2-preview", req["model"]?.jsonPrimitive?.content)
        val cfg = req["generation_config"]!!.toString()
        assertTrue(cfg.contains("\"diarization_mode\":\"speaker\""))
    }

    @Test fun catalogClientFetchesAndValidatesOverHttp() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val client = ModelCatalogClient(OkHttpClient(), server.url("/models.json").toString())

            // 1. Valid response
            server.enqueue(MockResponse().setResponseCode(200).setBody(sampleCatalogJson))
            val ok = client.fetchRaw(appVersion = 9)
            assertNotNull(ok)
            assertEquals("gemini-transcribe-2", ModelCatalog.parse(ok!!, 9)!!.defaultGemini().id)

            // 2. HTTP error
            server.enqueue(MockResponse().setResponseCode(500).setBody("oops"))
            assertNull(client.fetchRaw(appVersion = 9))

            // 3. Unsupported schema
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"schemaVersion":99}"""))
            assertNull(client.fetchRaw(appVersion = 9))

            // 4. Oversized payload (> 64 KiB)
            val huge = " ".repeat(70 * 1024)
            server.enqueue(MockResponse().setResponseCode(200).setBody(huge))
            assertNull(client.fetchRaw(appVersion = 9))
        } finally {
            server.shutdown()
        }
    }
}
