package io.github.stopthinkingman.kirok.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FbankGoldenTest {
    private val golden = VoiceTestSupport.loadFbankGolden()

    @Test
    fun goldenResourceShapeIsExpected() {
        assertEquals(VoiceTestSupport.syntheticSignal().size, golden.samples.size)
        assertEquals(Fbank.NUM_BINS, golden.bins)
        assertEquals(100, golden.frames)
    }

    @Test
    fun syntheticSignalMatchesPythonGenerator() {
        val kotlinSignal = VoiceTestSupport.syntheticSignal(golden.samples.size)
        val diff = VoiceTestSupport.maxAbsDiff(kotlinSignal, golden.samples)
        assertTrue("synthetic signal max abs diff = $diff", diff <= 1e-5)
    }

    @Test
    fun fbankMatchesPythonKaldiNativeFbank() {
        val actual = Fbank.compute(golden.samples)
        assertEquals(golden.frames, actual.size)
        val diff = VoiceTestSupport.maxAbsDiff(actual, golden.raw)
        println("FbankGoldenTest raw maxAbsDiff=$diff")
        assertTrue("fbank max abs diff = $diff (limit 1e-3)", diff <= 1e-3)
    }

    @Test
    fun fbankOfGeneratedSignalMatchesGolden() {
        val actual = Fbank.compute(VoiceTestSupport.syntheticSignal())
        assertEquals(golden.frames, actual.size)
        val diff = VoiceTestSupport.maxAbsDiff(actual, golden.raw)
        assertTrue("generated-signal fbank max abs diff = $diff (limit 1e-3)", diff <= 1e-3)
    }

    @Test
    fun cmnMatchesPythonReference() {
        val actual = Fbank.applyCmn(Fbank.compute(golden.samples))
        val diff = VoiceTestSupport.maxAbsDiff(actual, golden.cmn)
        println("FbankGoldenTest cmn maxAbsDiff=$diff")
        assertTrue("cmn max abs diff = $diff (limit 1e-3)", diff <= 1e-3)
    }
}
