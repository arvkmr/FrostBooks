package com.neuphonic.neutts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection

class NeuTtsAssetsTest {
    @Test
    fun totalAssetSizeIsPinned() {
        assertEquals(612_986_022L, NeuTtsAssets.TOTAL_BYTES)
        assertEquals(64, NeuTtsAssets.GGUF.sha256.length)
        assertEquals(64, NeuTtsAssets.CODEC.sha256.length)
        assertTrue(NeuTtsAssets.GGUF.url.contains(NeuTtsAssets.GGUF.revision))
        assertTrue(NeuTtsAssets.CODEC.url.contains(NeuTtsAssets.CODEC.revision))
    }

    @Test
    fun acceptsValidRangeResume() {
        assertEquals(
            ResumeDecision.CONTINUE,
            resumeDecision(1_024L, HttpURLConnection.HTTP_PARTIAL, "bytes 1024-2047/4096"),
        )
    }

    @Test
    fun restartsWhenServerIgnoresRange() {
        assertEquals(
            ResumeDecision.RESTART,
            resumeDecision(1_024L, HttpURLConnection.HTTP_OK, null),
        )
    }

    @Test
    fun rejectsMismatchedOrFailedRanges() {
        assertEquals(
            ResumeDecision.REJECT,
            resumeDecision(1_024L, HttpURLConnection.HTTP_PARTIAL, "bytes 0-2047/4096"),
        )
        assertEquals(ResumeDecision.REJECT, resumeDecision(1_024L, 416, null))
        assertEquals(ResumeDecision.REJECT, resumeDecision(0L, 500, null))
    }
}
