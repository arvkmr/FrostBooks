package com.example.pocket_tts_engine

import org.junit.Assert.*
import org.junit.Test

class TtsTextProcessorTest {

    // ── stripUnspokenCharacters ──────────────────────────────────────────

    @Test
    fun `stripUnspokenCharacters removes URLs`() {
        val input = "Check https://example.com for details."
        val result = TtsTextProcessor.stripUnspokenCharacters(input)
        assertFalse(result.contains("https://"))
        assertTrue(result.contains("Check"))
        assertTrue(result.contains("for details"))
    }

    @Test
    fun `stripUnspokenCharacters removes markdown code fences`() {
        val input = "Run ```kotlin\nval x = 1\n``` to see."
        val result = TtsTextProcessor.stripUnspokenCharacters(input)
        assertFalse(result.contains("```"))
    }

    @Test
    fun `stripUnspokenCharacters replaces inline code`() {
        val input = "Use `println` function."
        val result = TtsTextProcessor.stripUnspokenCharacters(input)
        assertTrue(result.contains("println"))
        assertFalse(result.contains("`"))
    }

    @Test
    fun `stripUnspokenCharacters extracts link text`() {
        val input = "See [the docs](https://docs.example.com) here."
        val result = TtsTextProcessor.stripUnspokenCharacters(input)
        assertTrue(result.contains("the docs"))
        assertFalse(result.contains("https://"))
        assertFalse(result.contains("]("))
    }

    @Test
    fun `stripUnspokenCharacters replaces ellipsis with comma`() {
        val result = TtsTextProcessor.stripUnspokenCharacters("Hello... world")
        assertTrue(result.contains(","))
        assertFalse(result.contains("..."))
    }

    @Test
    fun `stripUnspokenCharacters removes emoji`() {
        val result = TtsTextProcessor.stripUnspokenCharacters("Great job! 😊")
        assertFalse(result.contains("😊"))
        assertTrue(result.contains("Great job"))
    }

    @Test
    fun `stripUnspokenCharacters verbalizes whole numbers`() {
        assertEquals(
            "The book has six hundred ninety eight pages.",
            TtsTextProcessor.stripUnspokenCharacters("The book has 698 pages.")
        )
        assertEquals(
            "The total is five thousand five hundred sixty six.",
            TtsTextProcessor.stripUnspokenCharacters("The total is 5566.")
        )
    }

    @Test
    fun `stripUnspokenCharacters removes grouped number separators`() {
        assertEquals(
            "one million two hundred thirty four thousand five hundred sixty seven",
            TtsTextProcessor.stripUnspokenCharacters("1,234,567")
        )
    }

    @Test
    fun `number verbalization handles signs decimals and zeroes`() {
        assertEquals(
            "minus twelve point zero five",
            TtsTextProcessor.verbalizeNumbers("-12.05")
        )
        assertEquals("zero", TtsTextProcessor.verbalizeNumbers("0"))
        assertEquals("zero zero seven", TtsTextProcessor.verbalizeNumbers("007"))
    }

    @Test
    fun `number verbalization handles scale boundaries`() {
        assertEquals("one hundred", TtsTextProcessor.verbalizeNumbers("100"))
        assertEquals("one hundred one", TtsTextProcessor.verbalizeNumbers("101"))
        assertEquals("one thousand", TtsTextProcessor.verbalizeNumbers("1000"))
        assertEquals(
            "one billion one",
            TtsTextProcessor.verbalizeNumbers("1,000,000,001")
        )
    }

    @Test
    fun `number verbalization handles numeric ordinals`() {
        assertEquals(
            "The twenty first chapter and one thousandth page",
            TtsTextProcessor.verbalizeNumbers("The 21st chapter and 1000th page")
        )
    }

    @Test
    fun `number verbalization does not expose digits from removed URLs`() {
        assertEquals(
            "Archive has twelve items.",
            TtsTextProcessor.stripUnspokenCharacters(
                "Archive https://example.com/releases/2026 has 12 items."
            )
        )
    }

    @Test
    fun `number verbalization expands digits embedded in identifiers`() {
        assertEquals(
            "H two hundred sixty four and B two B use twelve examples",
            TtsTextProcessor.verbalizeNumbers("H264 and B2B use 12 examples")
        )
    }

    @Test
    fun `number verbalization expands dotted numeric sequences`() {
        assertEquals(
            "Version one point two point three",
            TtsTextProcessor.verbalizeNumbers("Version 1.2.3")
        )
    }

    @Test
    fun `number verbalization expands Unicode decimal digits`() {
        assertEquals(
            "six hundred ninety eight",
            TtsTextProcessor.verbalizeNumbers("٦٩٨")
        )
    }

    @Test
    fun `very large numbers fall back to individual digits without overflow`() {
        val result = TtsTextProcessor.verbalizeNumbers("1234567890123456789012345678901234567")

        assertFalse(result.any(Char::isDigit))
        assertTrue(result.startsWith("one two three four"))
    }

    // ── preprocessText ───────────────────────────────────────────────────

    @Test
    fun `preprocessText expands cannot contraction`() {
        val result = TtsTextProcessor.preprocessText("I can't do it")
        assertTrue(result.contains("cannot"))
        assertFalse(result.contains("can't"))
    }

    @Test
    fun `preprocessText expands I will contraction`() {
        val result = TtsTextProcessor.preprocessText("I'll be there")
        assertTrue(result.contains("I will"))
    }

    @Test
    fun `preprocessText expands they are contraction`() {
        val result = TtsTextProcessor.preprocessText("they're coming")
        assertTrue(result.contains("they are"))
    }

    @Test
    fun `preprocessText resolves I had with past participle`() {
        val result = TtsTextProcessor.preprocessText("I'd gone there before")
        assertTrue(result.contains("I had"))
    }

    @Test
    fun `preprocessText resolves I would without past participle`() {
        val result = TtsTextProcessor.preprocessText("I'd like to go")
        assertTrue(result.contains("I would"))
    }

    @Test
    fun `preprocessText handles pronoun apostrophe-s`() {
        // Pronouns like he/she/it keep the 's with apostrophe stripped
        val result = TtsTextProcessor.preprocessText("He's going home")
        assertFalse("Should not contain apostrophe: $result", result.contains("'"))
    }

    @Test
    fun `preprocessText resolves it is with got`() {
        val result = TtsTextProcessor.preprocessText("It's got to be done")
        assertFalse("Should not contain apostrophe: $result", result.contains("'"))
    }

    @Test
    fun `preprocessText strips possessive apostrophe`() {
        val result = TtsTextProcessor.preprocessText("John's book")
        // Possessive 's is kept as "s" without apostrophe
        assertFalse(result.contains("'"))
        assertTrue(result.contains("Johns"))
    }

    @Test
    fun `preprocessText normalizes smart quotes`() {
        val result = TtsTextProcessor.preprocessText("it’s done")
        assertTrue(result.contains("its"))
    }

    // ── chunkText ────────────────────────────────────────────────────────

    @Test
    fun `chunkText splits on sentence boundaries`() {
        val chunks = TtsTextProcessor.chunkText("Hello world. This is a test.")
        assertTrue(chunks.isNotEmpty())
        assertTrue(chunks.any { it.contains("Hello world") })
    }

    @Test
    fun `chunkText merges short sentences into minimum 5 words`() {
        val chunks = TtsTextProcessor.chunkText("Hi. Hello. Hey. How are you doing today? I am fine.")
        // Short sentences should be merged to reach 5+ words
        for (chunk in chunks.dropLast(1)) {
            val wordCount = chunk.trim().split("\\s+".toRegex()).size
            assertTrue("Chunk '$chunk' has $wordCount words, expected >= 5", wordCount >= 5)
        }
    }

    @Test
    fun `chunkText handles empty input`() {
        assertTrue(TtsTextProcessor.chunkText("").isEmpty())
        assertTrue(TtsTextProcessor.chunkText("   ").isEmpty())
    }

    @Test
    fun `preprocessText is idempotent on clean text`() {
        val clean = "Hello world. This is a test."
        val result = TtsTextProcessor.preprocessText(clean)
        // Clean text without contractions should remain largely unchanged
        assertTrue(result.contains("Hello world"))
    }
}
