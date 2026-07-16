package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderNarrationQueueTest {

    @Test
    fun `chapter event replayed after initial buffer is not enqueued twice`() {
        val queue = ReaderNarrationQueue()
        queue.begin(ebookId = 42, chapterIndices = listOf(3, 4))

        assertTrue(queue.claim(ebookId = 42, chapterIndex = 5))

        // The reader view can be recreated while the process-level TTS session
        // continues. Re-delivery of chapter 5 must not append it behind itself.
        assertFalse(queue.claim(ebookId = 42, chapterIndex = 5))
    }

    @Test
    fun `initial chapters cannot be claimed by a later loader callback`() {
        val queue = ReaderNarrationQueue()
        queue.begin(ebookId = 7, chapterIndices = listOf(0, 1))

        assertFalse(queue.claim(ebookId = 7, chapterIndex = 1))
        assertTrue(queue.claim(ebookId = 7, chapterIndex = 2))
    }

    @Test
    fun `chapter cannot leak between ebook sessions`() {
        val queue = ReaderNarrationQueue()
        queue.begin(ebookId = 7, chapterIndices = listOf(0, 1))

        assertFalse(queue.claim(ebookId = 8, chapterIndex = 2))

        queue.begin(ebookId = 8, chapterIndices = listOf(5))
        assertTrue(queue.isActiveFor(8))
        assertFalse(queue.isActiveFor(7))
        assertTrue(queue.claim(ebookId = 8, chapterIndex = 6))
    }
}
