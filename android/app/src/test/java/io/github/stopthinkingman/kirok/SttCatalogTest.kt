package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SttCatalogTest {
    private fun assetFile(): File {
        val candidates = listOf("src/main/assets/stt-catalog.json", "app/src/main/assets/stt-catalog.json", "android/app/src/main/assets/stt-catalog.json")
        return candidates.map(::File).firstOrNull { it.isFile } ?: error("stt-catalog.json not found from ${File(".").absolutePath}")
    }

    private fun realCatalog(): SttCatalog =
        SttCatalog.parse(assetFile().readText()) ?: error("asset catalog does not parse")

    @Test
    fun assetCatalogParsesAndMatchesPlan() {
        val c = realCatalog()
        assertEquals(1, c.schemaVersion)
        assertEquals(8, c.models.size)
        assertEquals(setOf("silero-vad", "silero-vad-v5", "pyannote-segmentation-3.0", "campplus-zh-cn-16k-common"), c.support.map { it.id }.toSet())
        val ids = c.models.map { it.id }
        assertTrue(ids.containsAll(listOf(
            "sense-voice-2024-07-17", "whisper-tiny", "whisper-large-v3-turbo", "nemotron-3.5-asr-streaming-0.6b",
            "parakeet-tdt-0.6b-v3", "parakeet-tdt-0.6b-v2", "parakeet-unified-en-0.6b",
        )))
        val korean = c.models.filter { it.korean }.map { it.id }.toSet()
        assertEquals(setOf("sense-voice-2024-07-17", "whisper-tiny", "whisper-large-v3-turbo", "nemotron-3.5-asr-streaming-0.6b", "tinyasr-ko"), korean)
        assertTrue(c.models.filter { !it.korean }.all { it.englishOnly })

        assertTrue(c.model("parakeet-tdt-0.6b-v3")!!.hidden)
        assertTrue("play" in c.model("sense-voice-2024-07-17")!!.hiddenFlavors)
        val github = c.visibleModels("github").map { it.id }
        val play = c.visibleModels("play").map { it.id }
        assertTrue("sense-voice-2024-07-17" in github)
        assertFalse("sense-voice-2024-07-17" in play)
        assertFalse("parakeet-tdt-0.6b-v3" in github)
        assertFalse("parakeet-tdt-0.6b-v3" in play)
        assertEquals("sense-voice-2024-07-17", c.defaultModelId("github"))
        assertEquals("nemotron-3.5-asr-streaming-0.6b", c.defaultModelId("play"))
        assertEquals("sense-voice-2024-07-17", c.defaults["github"])
        assertEquals("nemotron-3.5-asr-streaming-0.6b", c.defaults["play"])

        assertTrue("tinyasr-ko" in github && "tinyasr-ko" in play)
        assertEquals(5, github.count { id -> c.model(id)!!.korean })
        assertEquals(2, github.count { id -> c.model(id)!!.englishOnly })
        assertEquals(3, c.models.count { it.englishOnly })

        for (m in c.models) {
            assertTrue(m.url.startsWith("https://"))
            assertEquals(64, m.sha256.length)
            assertTrue(m.files.isNotEmpty())
            assertTrue(m.requiredFiles.all { it.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")) })
            val deps = c.requiredSupport(m.id).map { it.id }
            assertTrue(deps.containsAll(listOf("silero-vad", "pyannote-segmentation-3.0", "campplus-zh-cn-16k-common")))
            assertTrue(m.engineType in setOf("sense_voice", "whisper", "nemo_transducer", "nemotron_online", "tinyasr"))
            if (m.engineType == "sense_voice" || m.engineType == "whisper") assertTrue("${m.id} maxSegmentMs", m.maxSegmentMs < 30_000)
            assertTrue(m.maxSegmentMs in 1_000..60_000)
        }
        assertEquals(listOf("model.int8.onnx", "tokens.txt"), c.model("sense-voice-2024-07-17")!!.requiredFiles)
        assertEquals("sense-voice-2024-07-17", c.resolveModelId("", "github"))
        assertEquals("sense-voice-2024-07-17", c.resolveModelId("not-a-model", "github"))
        assertEquals("nemotron-3.5-asr-streaming-0.6b", c.resolveModelId("", "play"))
        assertNotNull(c.model("whisper-tiny"))
    }

    @Test
    fun tinyAsrIsPinnedAndLeftOutOf32Bit() {
        val c = realCatalog()
        val m = c.model("tinyasr-ko")!!
        assertTrue("a fixed commit", Regex("/resolve/[0-9a-f]{40}/").containsMatchIn(m.url))
        assertEquals(m.installedBytes, m.exactBytes)
        assertTrue("silero-vad-v5" in c.requiredSupport(m.id).map { it.id })
        val old = c.runnable(is64Bit = false)
        assertNull(old.model("tinyasr-ko"))
        assertEquals(c.models.size - 1, old.models.size)
        assertEquals("sense-voice-2024-07-17", old.resolveModelId("tinyasr-ko", "github"))
        assertEquals(c, c.runnable(is64Bit = true))
        assertNull("several files", c.model("sense-voice-2024-07-17")!!.exactBytes)
    }

    private fun minimal(json: String) = SttCatalog.parse(json)

    private val ok = """{
      "schemaVersion": 1, "defaults": {"github": "m1"},
      "models": [{"id":"m1","label":"M","url":"https://example.com/a.tar.bz2","sha256":"${"a".repeat(64)}",
        "downloadBytes": 10, "installedBytes": 10, "files": {"model":"a.onnx"}}],
      "support": []
    }"""

    @Test
    fun invalidCatalogsAreRejected() {
        assertNotNull(minimal(ok))
        assertNull(minimal(ok.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2")))
        assertNull(minimal(ok.replace("https://example.com", "http://example.com")))
        assertNull(minimal(ok.replace("a".repeat(64), "z".repeat(64))))
        assertNull(minimal(ok.replace("\"downloadBytes\": 10", "\"downloadBytes\": 0")))
        assertNull(minimal(ok.replace("a.onnx", "../a.onnx")))
        assertNull(minimal(ok.replace("a.onnx", "/etc/passwd")))
        assertNull(minimal(ok.replace("\"support\": []", "\"support\": [] ").replace("\"files\": {\"model\":\"a.onnx\"}", "\"files\": {\"model\":\"a.onnx\"},\"requires\":[\"missing\"]")))
        assertNull(minimal(ok.replace("\"github\": \"m1\"", "\"github\": \"nope\"")))
        assertNull(minimal("not json"))
    }
}
