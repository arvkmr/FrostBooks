package com.krossreg.frostbooksplayer.core.listenread

import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceBoundaryTest {
    @Test
    fun `selects silence near target without leaving duration limits`() {
        val samples = FloatArray(18 * 16_000) { 0.2f }
        for (index in 11 * 16_000 until 12 * 16_000) samples[index] = 0f

        val cut = SilenceBoundary.findCutMs(samples, isFinalWindow = false)

        assertTrue(cut in 10_500L..12_500L)
        assertTrue(cut in ListenReadConfig.MIN_SEGMENT_MS..ListenReadConfig.MAX_SEGMENT_MS)
    }
}
