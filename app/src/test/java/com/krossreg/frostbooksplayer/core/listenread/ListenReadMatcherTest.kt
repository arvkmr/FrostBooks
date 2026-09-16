package com.krossreg.frostbooksplayer.core.listenread

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenReadMatcherTest {
    private val paragraphs = listOf(
        paragraph(0, 0, "The rain moved softly across the old glass while everyone waited in silence."),
        paragraph(1, 90, "Mara lifted the brass lantern and walked slowly into the narrow underground passage."),
        paragraph(2, 190, "At the final door she heard three quiet knocks and remembered her father's warning."),
        paragraph(3, 290, "Beyond the door the river shone silver beneath a sky filled with winter stars."),
    )

    @Test
    fun `normalization folds case punctuation and diacritics`() {
        assertEquals("deja vu cafe", ListenReadMatcher.normalize("Déjà-vu, CAFÉ!"))
    }

    @Test
    fun `paragraph offsets use the exact rendered chapter string`() {
        val text = "Chapter One\n\nFirst paragraph.\nSecond paragraph.\n\n"
        val parsed = ListenReadParagraphs.fromFormattedChapter(text, 4, 10)

        assertEquals(listOf(10, 11, 12), parsed.map { it.sequenceIndex })
        assertEquals("First paragraph.", text.substring(parsed[1].start, parsed[1].endExclusive))
        assertEquals(4, parsed[2].chapterIndex)
    }

    @Test
    fun `matches a short noisy ASR excerpt inside a longer paragraph`() {
        val match = ListenReadMatcher.match(
            "mara lifted brass lanturn and walked into the narrow under ground passage",
            0.78f,
            paragraphs,
        )

        assertEquals(1, match?.paragraph?.sequenceIndex)
        assertTrue((match?.score ?: 0f) >= 0.58f)
    }

    @Test
    fun `continuity permits a useful lower confidence neighboring anchor`() {
        val match = ListenReadMatcher.match(
            "at final door she heard three knocks remembered fathers warning",
            0.35f,
            paragraphs,
            previousSequenceIndex = 1,
        )

        assertEquals(2, match?.paragraph?.sequenceIndex)
    }

    @Test
    fun `ambiguous repeated text is not accepted`() {
        val repeated = listOf(
            paragraph(0, 0, "He opened the door and stepped into the quiet room without speaking."),
            paragraph(1, 100, "He opened the door and stepped into the quiet room without speaking."),
        )

        assertNull(ListenReadMatcher.match("opened the door stepped into the quiet room", 0.9f, repeated))
    }

    @Test
    fun `diagnostics retain rejected best candidate and reason`() {
        val decision = ListenReadMatcher.evaluate("too short", 0f, paragraphs)

        assertNull(decision.match)
        assertTrue(decision.reason.contains("2 tokens"))
    }

    @Test
    fun `strong evidence can relocate after chapter count mismatch`() {
        val match = ListenReadMatcher.match(
            "beyond the door the river shone silver beneath a sky filled with winter stars",
            0.95f,
            paragraphs,
            previousSequenceIndex = 0,
        )

        assertEquals(3, match?.paragraph?.sequenceIndex)
    }


    @Test
    fun `prepared index relocates globally among many distractors`() {
        val corpus = buildList {
            repeat(600) { i ->
                add(
                    paragraph(
                        index = i,
                        start = i * 500,
                        text = "The carriage rolled past field number $i while the driver hummed a tune " +
                            "about winter, and none of the passengers said anything worth repeating here.",
                    ),
                )
            }
            add(paragraph(600, 600 * 500, "Beyond the door the river shone silver beneath a sky filled with winter stars."))
            repeat(600) { i ->
                add(
                    paragraph(
                        index = 601 + i,
                        start = (601 + i) * 500,
                        text = "Another filler paragraph number $i about market days and long roads " +
                            "that shares no words with the spoken turn.",
                    ),
                )
            }
        }
        val prepared = ListenReadMatcher.prepare(corpus)

        val match = ListenReadMatcher.match(
            "beyond the door the river shone silver beneath a sky filled with winter stars",
            0.95f,
            prepared,
        )

        assertEquals(600, match?.paragraph?.sequenceIndex)
    }

    @Test
    fun `compact trigram index preserves distinct string trigram semantics`() {
        listOf(
            "",
            "a",
            "ab",
            "abc",
            "abca bcab",
            "καλημέρα κόσμε",
            "winter winter winter",
        ).forEach { value ->
            val compact = value.replace(" ", "")
            val expectedCount = if (compact.length <= 3) {
                1
            } else {
                (0..compact.length - 3).mapTo(linkedSetOf()) { compact.substring(it, it + 3) }.size
            }

            assertEquals(expectedCount, ListenReadMatcher.characterTrigrams(value).size)
        }
    }

    @Test
    fun `compact trigram scoring equals the previous string implementation`() {
        listOf(
            "winter winter lantern crossed the silent river" to
                "the winter lantern crossed the silent silver river before dawn",
            "καλημερα κοσμε the traveler entered the ancient gate" to
                "καλημερα κοσμε and the traveler entered through the ancient gate",
        ).forEach { (left, right) ->
            val normalizedLeft = ListenReadMatcher.normalize(left)
            val normalizedRight = ListenReadMatcher.normalize(right)

            assertEquals(
                referenceStringSimilarity(normalizedLeft, normalizedRight, 0.73f),
                ListenReadMatcher.similarity(normalizedLeft, normalizedRight, 0.73f),
                0.000001f,
            )
        }
    }

    @Test
    fun `prepared index preserves matches that span paragraph boundaries`() {
        val split = listOf(
            paragraph(0, 0, "Mara lifted the brass lantern and stepped carefully"),
            paragraph(1, 60, "into the narrow underground passage before sunrise."),
            paragraph(2, 130, "The market opened late after the winter storm."),
        )

        val match = ListenReadMatcher.match(
            "mara lifted the brass lantern and stepped carefully into the narrow underground passage",
            0.9f,
            ListenReadMatcher.prepare(split),
        )

        assertEquals(0, match?.startParagraph?.sequenceIndex)
        assertEquals(1, match?.endParagraph?.sequenceIndex)
        val expectedScore = referenceStringSimilarity(
            ListenReadMatcher.normalize(
                "mara lifted the brass lantern and stepped carefully into the narrow underground passage",
            ),
            ListenReadMatcher.normalize(split.take(2).joinToString(" ") { it.text }),
            0.9f,
        )
        assertEquals(expectedScore, match?.score ?: -1f, 0.000001f)
    }

    /** The allocation-heavy implementation used before the compact prepared index. */
    private fun referenceStringSimilarity(left: String, right: String, confidence: Float): Float {
        val leftTokens = left.split(' ').filter(String::isNotBlank)
        val rightTokens = right.split(' ').filter(String::isNotBlank)
        if (leftTokens.isEmpty() || rightTokens.size < 4) return 0f
        val lcs = referenceLcsLength(leftTokens, rightTokens).toFloat() / leftTokens.size
        val leftNgrams = referenceCharacterTrigrams(left)
        val rightNgrams = referenceCharacterTrigrams(right)
        val trigrams = leftNgrams.intersect(rightNgrams).size.toFloat() / leftNgrams.size
        val leftTokenSet = leftTokens.toSet()
        val tokenContainment = leftTokenSet.intersect(rightTokens.toSet()).size.toFloat() / leftTokenSet.size
        val extraCandidateRatio =
            (rightTokens.size - leftTokens.size).coerceAtLeast(0).toFloat() / rightTokens.size
        return (0.45f * lcs + 0.25f * trigrams + 0.20f * tokenContainment +
            0.10f * confidence.coerceIn(0f, 1f) - 0.15f * extraCandidateRatio)
            .coerceIn(0f, 1f)
    }

    private fun referenceCharacterTrigrams(value: String): Set<String> {
        val compact = value.replace(" ", "")
        if (compact.length <= 3) return setOf(compact)
        return (0..compact.length - 3).mapTo(linkedSetOf()) { compact.substring(it, it + 3) }
    }

    private fun referenceLcsLength(left: List<String>, right: List<String>): Int {
        val previous = IntArray(right.size + 1)
        val current = IntArray(right.size + 1)
        for (token in left) {
            for (index in right.indices) {
                current[index + 1] = if (token == right[index]) previous[index] + 1
                else maxOf(previous[index + 1], current[index])
            }
            current.copyInto(previous)
            current.fill(0)
        }
        return previous.last()
    }

    private fun paragraph(index: Int, start: Int, text: String) = EbookParagraph(
        sequenceIndex = index,
        chapterIndex = 0,
        start = start,
        endExclusive = start + text.length,
        text = text,
    )
}
