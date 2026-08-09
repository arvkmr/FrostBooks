package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.AudioFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFileIdentityTest {
    @Test
    fun `progress mutation does not change chapter identity`() {
        val chapter = audioFile(elapsed = 0f)
        val lookup = audioFile(elapsed = 47f)
        val originalHash = chapter.hashCode()

        chapter.elapsedSeconds = 91f

        assertEquals(originalHash, chapter.hashCode())
        assertEquals(chapter, lookup)
        assertTrue(listOf(chapter).contains(lookup))
    }

    private fun audioFile(elapsed: Float) = AudioFile(
        id = 1,
        index = 2,
        path = "content://book/file.m4b",
        name = "Chapter",
        durationinSecs = 120f,
        elapsedSeconds = elapsed,
        audioBookId = 7,
        startTimeMs = 30_000,
        size = 100,
    )
}
