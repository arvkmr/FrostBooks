package com.krossreg.emotion

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule

class EmotionAssetsTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test
    fun `pinned asset byte total is exact`() {
        assertTrue(EmotionAssets.ALL.sumOf { it.size } == 84_004_137L)
    }

    @Test
    fun `range validation accepts only requested start`() {
        assertTrue(validContentRange("bytes 1024-2047/4096", 1024))
        assertFalse(validContentRange("bytes 0-2047/4096", 1024))
        assertFalse(validContentRange(null, 1024))
    }

    @Test
    fun `ignored range restarts while valid range resumes`() {
        assertTrue(resumeDecision(1_024, 200, null) == ResumeDecision.RESTART)
        assertTrue(resumeDecision(1_024, 206, "bytes 1024-4095/4096") == ResumeDecision.CONTINUE)
        assertTrue(resumeDecision(1_024, 206, "bytes 0-4095/4096") == ResumeDecision.REJECT)
        assertTrue(resumeDecision(0, 503, null) == ResumeDecision.REJECT)
    }

    @Test
    fun `truncated and checksum mismatched files are never valid`() {
        val file = temporary.newFile("asset.part")
        file.writeText("bad")
        val spec = EmotionAssetSpec("asset", 4L, "81f52337ebb4cb1668e9ff65829c7b1a4553c2584650f03a7e1cc7d2295b5f18")
        assertFalse(valid(file, spec))
        assertTrue(validPartialBytes(file, spec) == 3L)
        file.writeText("bad!")
        assertFalse(valid(file, spec))
        assertTrue(validPartialBytes(file, spec) == 0L)
    }
}
