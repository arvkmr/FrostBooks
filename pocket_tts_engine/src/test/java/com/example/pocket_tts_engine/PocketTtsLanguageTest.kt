package com.example.pocket_tts_engine

import org.junit.Assert.assertEquals
import org.junit.Test

class PocketTtsLanguageTest {

    @Test
    fun modelPathsMatchPublishedOnnxDirectories() {
        assertEquals("english_2026-04", PocketTtsLanguage.ENGLISH.modelPath)
        assertEquals("french_24l", PocketTtsLanguage.FRENCH.modelPath)
        assertEquals("german_24l", PocketTtsLanguage.GERMAN.modelPath)
        assertEquals("italian_24l", PocketTtsLanguage.ITALIAN.modelPath)
        assertEquals("portuguese_24l", PocketTtsLanguage.PORTUGUESE.modelPath)
        assertEquals("spanish_24l", PocketTtsLanguage.SPANISH.modelPath)
    }

    @Test
    fun regionalLanguageCodesResolveToTheirBaseLanguage() {
        assertEquals(PocketTtsLanguage.PORTUGUESE, PocketTtsLanguage.fromCode("pt-BR"))
        assertEquals(PocketTtsLanguage.FRENCH, PocketTtsLanguage.fromCode("fr_FR"))
    }
}
