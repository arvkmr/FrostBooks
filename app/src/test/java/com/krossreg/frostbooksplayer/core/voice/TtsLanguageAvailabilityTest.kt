package com.krossreg.frostbooksplayer.core.voice

import com.example.pocket_tts_engine.PocketTtsLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

class TtsLanguageAvailabilityTest {

    @Test
    fun onlyEnglishIsSelectable() {
        assertEquals(
            listOf(PocketTtsLanguage.ENGLISH),
            TtsLanguageAvailability.selectableLanguages,
        )
    }

    @Test
    fun unsupportedSelectionsNormalizeToEnglish() {
        assertEquals(
            PocketTtsLanguage.ENGLISH,
            TtsLanguageAvailability.normalizeSelection("pt"),
        )
        assertEquals(
            PocketTtsLanguage.ENGLISH,
            TtsLanguageAvailability.normalizeSelection("de-DE"),
        )
        assertEquals(false, TtsLanguageAvailability.isSelectable("fr"))
        assertEquals(true, TtsLanguageAvailability.isSelectable("en-US"))
    }
}
