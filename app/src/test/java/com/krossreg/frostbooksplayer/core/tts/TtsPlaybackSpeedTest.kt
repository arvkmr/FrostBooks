package com.krossreg.frostbooksplayer.core.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsPlaybackSpeedTest {
    @Test
    fun playbackSpeedIsBoundedToTheAudioTrackRange() {
        assertEquals(0.5f, TtsNarrationManager.normalizePlaybackSpeed(0.1f), 0f)
        assertEquals(1.15f, TtsNarrationManager.normalizePlaybackSpeed(1.15f), 0f)
        assertEquals(2f, TtsNarrationManager.normalizePlaybackSpeed(3f), 0f)
        assertEquals(1f, TtsNarrationManager.normalizePlaybackSpeed(Float.NaN), 0f)
    }

    @Test
    fun qwenVariantAndPlaybackSliderAreCombined() {
        assertEquals(1.15f, TtsNarrationManager.effectivePlaybackSpeed(1.15f, 1f), 1e-6f)
        assertEquals(1.38f, TtsNarrationManager.effectivePlaybackSpeed(1.15f, 1.2f), 1e-6f)
        assertEquals(0.7f, TtsNarrationManager.effectivePlaybackSpeed(1.4f, 0.5f), 1e-6f)
        assertEquals(2f, TtsNarrationManager.effectivePlaybackSpeed(1.8f, 2f), 0f)
    }
}
