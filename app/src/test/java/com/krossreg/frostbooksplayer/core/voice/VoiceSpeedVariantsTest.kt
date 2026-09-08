package com.krossreg.frostbooksplayer.core.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceSpeedVariantsTest {

    @Test
    fun `base name strips legacy variant suffixes`() {
        assertEquals("azelma", VoiceSpeedVariants.baseName("azelma_very_fast.safetensors"))
        assertEquals("custom_voice", VoiceSpeedVariants.baseName("custom_voice_brisk"))
        assertEquals("alba", VoiceSpeedVariants.baseName("alba"))
    }

    @Test
    fun `file name always resolves to the normal embedding`() {
        assertEquals(
            "azelma_normal.safetensors",
            VoiceSpeedVariants.fileName("azelma_very_fast.safetensors")
        )
    }

    @Test
    fun `fallback keeps normal embedding ahead of legacy variants`() {
        assertEquals(
            listOf(
                "alba_normal.safetensors",
                "alba.safetensors",
                "alba_very_fast.safetensors",
                "alba_brisk.safetensors",
                "alba_fast.safetensors"
            ),
            VoiceSpeedVariants.fallbackFileNames("alba.safetensors")
        )
    }

    @Test
    fun `parse speed migrates legacy names and clamps floats`() {
        assertEquals(1f, VoiceSpeedVariants.parseSpeed("normal"))
        assertEquals(1.15f, VoiceSpeedVariants.parseSpeed("brisk"))
        assertEquals(1.4f, VoiceSpeedVariants.parseSpeed("fast"))
        assertEquals(1.8f, VoiceSpeedVariants.parseSpeed("turbo"))
        assertEquals(1.5f, VoiceSpeedVariants.parseSpeed("1.5"))
        assertEquals(1f, VoiceSpeedVariants.parseSpeed(null))
        assertEquals(VoiceSpeedVariants.MAX_SPEED, VoiceSpeedVariants.parseSpeed("3.0"))
        assertEquals(VoiceSpeedVariants.MIN_SPEED, VoiceSpeedVariants.parseSpeed("0.1"))
    }

    @Test
    fun `format speed round trips through parse`() {
        assertEquals(1.5f, VoiceSpeedVariants.parseSpeed(VoiceSpeedVariants.formatSpeed(1.5f)))
    }
}
