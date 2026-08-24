package com.krossreg.frostbooksplayer.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class TtsEngineIdTest {

    @Test
    fun `preference values round trip`() {
        TtsEngineId.entries.forEach { engine ->
            assertSame(engine, TtsEngineId.fromPreference(engine.preferenceValue))
        }
    }

    @Test
    fun `null and unknown preferences fall back to pocket`() {
        assertSame(TtsEngineId.POCKET_TTS, TtsEngineId.fromPreference(null))
        assertSame(TtsEngineId.POCKET_TTS, TtsEngineId.fromPreference(""))
        assertSame(TtsEngineId.POCKET_TTS, TtsEngineId.fromPreference("bogus_engine"))
        // The qwen-tts branch stored "qwen3_tts" under the same key; it must
        // never be misread as an engine this build supports.
        assertSame(TtsEngineId.POCKET_TTS, TtsEngineId.fromPreference("qwen3_tts"))
    }

    @Test
    fun `preference key matches the qwen-tts branch scheme`() {
        assertEquals("tts_engine", TtsEngineId.PREFERENCE_KEY)
        assertEquals("pocket_tts", TtsEngineId.POCKET_TTS.preferenceValue)
    }
}
