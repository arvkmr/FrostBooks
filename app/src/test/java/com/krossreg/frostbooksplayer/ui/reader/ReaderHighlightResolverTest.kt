package com.krossreg.frostbooksplayer.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReaderHighlightResolverTest {

    @Test
    fun `canonical chapter formatting is identical for every loading path`() {
        assertEquals(
            "Chapter Five\n\nThe sentence starts here.\n\n",
            formatReaderChapter("Chapter Five", "The sentence starts here.")
        )
    }

    @Test
    fun `resolver keeps an exact predicted range`() {
        val text = "Chapter\n\nThe sentence starts here."
        val sentence = "The sentence starts here."
        val start = text.indexOf(sentence)

        assertEquals(
            ResolvedHighlightRange(start, start + sentence.length),
            ReaderHighlightResolver.resolve(text, sentence, start, start + sentence.length)
        )
    }

    @Test
    fun `resolver corrects the former two-character append drift`() {
        val text = "Chapter\n\nThe sentence starts here."
        val sentence = "The sentence starts here."
        val actualStart = text.indexOf(sentence)
        val staleStart = actualStart + 2

        assertEquals(
            ResolvedHighlightRange(actualStart, actualStart + sentence.length),
            ReaderHighlightResolver.resolve(
                text,
                sentence,
                staleStart,
                staleStart + sentence.length
            )
        )
    }

    @Test
    fun `resolver chooses the duplicate nearest the predicted position`() {
        val sentence = "Repeated sentence."
        val text = "$sentence Something else. $sentence"
        val secondStart = text.lastIndexOf(sentence)

        assertEquals(
            ResolvedHighlightRange(secondStart, secondStart + sentence.length),
            ReaderHighlightResolver.resolve(text, sentence, secondStart + 2, text.length + 2)
        )
    }

    @Test
    fun `resolver returns null when sentence is absent`() {
        assertNull(ReaderHighlightResolver.resolve("Rendered text", "Missing", 0, 7))
    }
}
