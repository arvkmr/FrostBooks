package com.krossreg.frostbooksplayer.core.voice

import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCatalogTest {

    @Test
    fun everyCatalogVoiceUsesTheOnnxWavRepository() {
        val expectedBase =
            "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/wavs/"

        assertTrue(VoiceCatalog.ALL.isNotEmpty())
        VoiceCatalog.ALL.forEach { voice ->
            assertTrue(voice.wavUrl.startsWith(expectedBase))
            assertTrue(!voice.wavUrl.endsWith(".safetensors"))
        }
    }
}
