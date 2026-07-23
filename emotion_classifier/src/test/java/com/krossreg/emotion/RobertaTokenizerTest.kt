package com.krossreg.emotion

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class RobertaTokenizerTest {
    private fun officialTokenizer(): RobertaTokenizer {
        val vocabulary = File("/private/tmp/neutts_emotion_vocab.json")
        val merges = File("/private/tmp/neutts_emotion_merges.txt")
        assumeTrue("Pinned tokenizer files are unavailable", vocabulary.isFile && merges.isFile)
        return RobertaTokenizer.fromFiles(vocabulary, merges)
    }

    @Test
    fun `matches known Hugging Face RoBERTa token ids`() {
        val tokenizer = officialTokenizer()
        assertArrayEquals(longArrayOf(0, 31414, 232, 328, 2), tokenizer.encode("Hello world!").inputIds)
        assertArrayEquals(longArrayOf(0, 100, 657, 47, 4, 2), tokenizer.encode("I love you.").inputIds)
        assertArrayEquals(
            longArrayOf(0, 170, 17, 27, 548, 117, 1114, 93, 3127, 4, 2),
            tokenizer.encode("We’ve no idea — truly.").inputIds,
        )
    }

    @Test
    fun `head and tail truncation retains both ends`() {
        val tokenizer = officialTokenizer()
        val full = tokenizer.encode((1..80).joinToString(" ") { "word$it" }, maxLength = 512).inputIds
        val truncated = tokenizer.encode((1..80).joinToString(" ") { "word$it" }, maxLength = 12).inputIds
        assertEquals(12, truncated.size)
        assertArrayEquals(full.sliceArray(0..5), truncated.sliceArray(0..5))
        assertArrayEquals(full.takeLast(6).toLongArray(), truncated.takeLast(6).toLongArray())
    }

    @Test
    fun `context keeps nearest text from both sides`() {
        val tokenizer = officialTokenizer()
        val encoding = tokenizer.encodeContext(
            before = (1..100).joinToString(" ") { "before$it" },
            after = (1..100).joinToString(" ") { "after$it" },
        )
        assertEquals(128, encoding.inputIds.size)
        assertEquals(RobertaTokenizer.BOS_ID.toLong(), encoding.inputIds.first())
        assertEquals(RobertaTokenizer.EOS_ID.toLong(), encoding.inputIds.last())
    }

    @Test
    fun `dynamic padding uses pad id and zero attention`() {
        val tokenizer = officialTokenizer()
        val (ids, masks) = tokenizer.encodeBatch(listOf("Short.", "This is a longer sentence."))
        assertEquals(ids[1].size, ids[0].size)
        for (index in masks[0].indices) {
            if (masks[0][index] == 0L) assertEquals(RobertaTokenizer.PAD_ID.toLong(), ids[0][index])
        }
    }
}
