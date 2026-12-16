package io.github.stopthinkingman.kirok.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class VoiceEmbedderJvmTest {
    private val signal = VoiceTestSupport.syntheticSignal()

    @Test
    fun defaultModelMatchesPythonEmbedding() {
        val spec = VoiceModels.default
        val modelPath = VoiceTestSupport.findModelPath(spec)
        assumeTrue("model not present locally: ${spec.fileName}", modelPath != null)
        val golden = VoiceTestSupport.loadEmbeddingGolden(spec.id)
        assumeTrue("golden embedding not present: ${spec.id}", golden != null)
        val actual = embed(modelPath!!, golden!!.size)
        val cosine = VoiceTestSupport.cosine(actual, golden)
        println("VoiceEmbedderJvmTest default=${spec.id} dim=${golden.size} cosine=$cosine")
        assertTrue("default model cosine = $cosine (dim ${golden.size})", cosine >= 0.999)
    }

    @Test
    fun allAvailableCandidateModelsMatchPythonEmbedding() {
        var tested = 0
        for (spec in VoiceModels.candidates) {
            val modelPath = VoiceTestSupport.findModelPath(spec) ?: continue
            val golden = VoiceTestSupport.loadEmbeddingGolden(spec.id)
            if (golden == null) continue
            val actual = embed(modelPath, golden.size)
            val cosine = VoiceTestSupport.cosine(actual, golden)
            println("VoiceEmbedderJvmTest ${spec.id} dim=${golden.size} cosine=$cosine")
            assertTrue("${spec.id} cosine = $cosine (dim ${golden.size})", cosine >= 0.999)
            tested++
        }
        assumeTrue("no candidate model files found locally", tested > 0)
    }

    @Test
    fun modelMetadataProvidesDimensionAndTensorNames() {
        val spec = VoiceModels.default
        val modelPath = VoiceTestSupport.findModelPath(spec)
        assumeTrue("model not present locally: ${spec.fileName}", modelPath != null)
        val golden = VoiceTestSupport.loadEmbeddingGolden(spec.id)!!
        VoiceEmbedder.open(modelPath!!).use { embedder ->
            assertEquals(golden.size, embedder.dim)
            assertEquals(Fbank.SAMPLE_RATE, embedder.sampleRate)
            assertTrue(embedder.inputName.isNotBlank())
            assertTrue(embedder.outputName.isNotBlank())
        }
    }

    private fun embed(modelPath: java.nio.file.Path, expectedDim: Int): FloatArray {
        VoiceEmbedder.open(modelPath).use { embedder ->
            assertEquals(expectedDim, embedder.dim)
            return embedder.embedSamples(signal)
        }
    }
}
