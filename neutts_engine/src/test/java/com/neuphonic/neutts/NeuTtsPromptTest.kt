package com.neuphonic.neutts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NeuTtsPromptTest {
    private val reference = NeuTtsSpeakerReference("Reference text.", intArrayOf(4, 21))

    @Test
    fun normalizesUnicodeAndSmartQuotes() {
        assertEquals("A 'quote' \"here\"", NeuTtsText.normalize("Ａ ‘quote’ “here”"))
    }

    @Test
    fun neutralPromptMatchesUpstreamSpacing() {
        assertEquals(
            "<|TEXT_PROMPT_START|>Reference text. Hello.<|TEXT_PROMPT_END|>" +
                "<|SPEECH_GENERATION_START|><|speech_4|><|speech_21|>",
            NeuTtsText.prompt(reference, "Hello.", NeuTtsEmotion.NEUTRAL),
        )
    }

    @Test
    fun emotionalPromptUsesOneSpecialTokenWithoutAddedSpaces() {
        assertEquals(
            "<|TEXT_PROMPT_START|>Reference text.<|HAPPY|>Hello.<|TEXT_PROMPT_END|>" +
                "<|SPEECH_GENERATION_START|><|speech_4|><|speech_21|>",
            NeuTtsText.prompt(reference, "Hello.", NeuTtsEmotion.HAPPY),
        )
    }

    @Test
    fun parsesOnlyCompleteSpeechPieces() {
        assertEquals(4082, NeuTtsText.speechIndex("<|speech_4082|>"))
        assertNull(NeuTtsText.speechIndex("4082"))
        assertNull(NeuTtsText.speechIndex("<|speech_-1|>"))
        assertNull(NeuTtsText.speechIndex("<|HAPPY|>"))
    }

    @Test
    fun validatesPreviewRequestBounds() {
        NeuTtsRequest(text = "Hello", temperature = 0.1f, topK = 1, threads = 1).validateOrThrow()
        NeuTtsRequest(text = "Hello", temperature = 2f, topK = 100, threads = 3).validateOrThrow()
        NeuTtsRequest(text = "Hello", threads = 6, codecFramesPerChunk = 50).validateOrThrow()
        assertThrows(NeuTtsFailure.InvalidRequest::class.java) {
            NeuTtsRequest(text = " ").validateOrThrow()
        }
        assertThrows(NeuTtsFailure.InvalidRequest::class.java) {
            NeuTtsRequest(text = "x".repeat(501)).validateOrThrow()
        }
        assertThrows(NeuTtsFailure.InvalidRequest::class.java) {
            NeuTtsRequest(text = "Hello", threads = 7).validateOrThrow()
        }
        assertThrows(NeuTtsFailure.InvalidRequest::class.java) {
            NeuTtsRequest(text = "Hello", codecFramesPerChunk = 40).validateOrThrow()
        }
    }
}
