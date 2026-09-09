package com.krossreg.frostbooksplayer.core.voice

import com.krossreg.frostbooksplayer.PocketTtsAssetManifest
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCatalogTest {

    /**
     * The base was `.../resolve/main/...` until the voice sources were pinned to the same
     * immutable revision as the models, so that a published build always fetches the recordings
     * its hashes were generated from. `main` here would silently unpin them again.
     */
    @Test
    fun everyCatalogVoiceUsesThePinnedOnnxWavRepository() {
        val expectedBase = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/" +
            "${PocketTtsAssetManifest.REVISION}/onnx/wavs/"

        assertTrue(VoiceCatalog.ALL.isNotEmpty())
        VoiceCatalog.ALL.forEach { voice ->
            assertTrue(
                "${voice.name} is not pinned: ${voice.wavUrl}",
                voice.wavUrl.startsWith(expectedBase),
            )
            assertTrue(!voice.wavUrl.endsWith(".safetensors"))
        }
    }
}
