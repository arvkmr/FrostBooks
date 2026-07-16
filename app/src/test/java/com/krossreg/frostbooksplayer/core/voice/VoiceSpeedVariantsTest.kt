package com.krossreg.frostbooksplayer.core.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceSpeedVariantsTest {

    @Test
    fun `requested speed replaces any saved variant suffix`() {
        assertEquals(
            "azelma_brisk.safetensors",
            VoiceSpeedVariants.fileName("azelma_very_fast.safetensors", "brisk")
        )
    }

    @Test
    fun `turbo maps to native very fast variant`() {
        assertEquals(
            "custom_voice_very_fast.safetensors",
            VoiceSpeedVariants.fileName("custom_voice.safetensors", "turbo")
        )
    }

    @Test
    fun `fallback keeps requested variant ahead of legacy base embedding`() {
        assertEquals(
            listOf(
                "alba_fast.safetensors",
                "alba.safetensors",
                "alba_normal.safetensors",
                "alba_brisk.safetensors",
                "alba_very_fast.safetensors"
            ),
            VoiceSpeedVariants.fallbackFileNames("alba.safetensors", "fast")
        )
    }
}
