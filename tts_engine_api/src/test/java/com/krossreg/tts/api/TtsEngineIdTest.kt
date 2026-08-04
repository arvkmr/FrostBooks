package com.krossreg.tts.api

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsEngineIdTest {
    @Test
    fun missingOrUnknownPreferenceKeepsPocketDefault() {
        assertEquals(TtsEngineId.POCKET_TTS, TtsEngineId.fromPreference(null))
        assertEquals(TtsEngineId.POCKET_TTS, TtsEngineId.fromPreference("unknown"))
    }

    @Test
    fun qwenPreferenceRoundTrips() {
        assertEquals(
            TtsEngineId.QWEN3_TTS,
            TtsEngineId.fromPreference(TtsEngineId.QWEN3_TTS.preferenceValue),
        )
    }
}
