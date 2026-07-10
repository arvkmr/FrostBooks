package com.krossreg.frostbooksplayer.core.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCatalogPremiumTest {

    @Test
    fun `only Alba and Anna are free`() {
        assertTrue(VoiceCatalog.isFreeVoice("alba"))
        assertTrue(VoiceCatalog.isFreeVoice("anna"))
        assertTrue(VoiceCatalog.isFreeVoice("alba_normal.safetensors"))
        assertFalse(VoiceCatalog.isPremiumVoice("alba"))
        assertTrue(VoiceCatalog.isPremiumVoice("bill_boerst"))
        assertTrue(VoiceCatalog.isPremiumVoice("a_cloned_voice"))
    }
}
