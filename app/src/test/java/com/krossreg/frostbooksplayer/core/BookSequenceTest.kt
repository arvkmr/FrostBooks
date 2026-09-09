package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.BookSequence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookSequenceTest {

    @Test
    fun parsePrefixReadsNamedAndNumericPrefixes() {
        assertEquals(
            BookSequence.Prefix(5, 3, "Network Effect"),
            BookSequence.parsePrefix("Book 005 - Network Effect"),
        )
        assertEquals(
            BookSequence.Prefix(3, 2, "Rogue Protocol"),
            BookSequence.parsePrefix("03 - Rogue Protocol"),
        )
        assertEquals(
            BookSequence.Prefix(2, 1, "Title"),
            BookSequence.parsePrefix("Vol. 2 - Title"),
        )
        assertEquals(
            BookSequence.Prefix(4, 1, "Title"),
            BookSequence.parsePrefix("bk 4: Title"),
        )
        assertEquals(
            BookSequence.Prefix(12, 2, "Title"),
            BookSequence.parsePrefix("12 Title"),
        )
    }

    @Test
    fun parsePrefixRejectsValuesWithoutAStatedNumber() {
        assertNull(BookSequence.parsePrefix("Children of Time"))
        assertNull(BookSequence.parsePrefix("1984"))
        assertNull(BookSequence.parsePrefix("Book 3"))
        assertNull(BookSequence.parsePrefix(""))
    }

    @Test
    fun explicitNumberPrefersThePhysicalFilename() {
        assertEquals(
            2,
            BookSequence.explicitNumberOf(
                title = "All Systems Red",
                sourcePaths = listOf("/Audiobooks/Murderbot/02 - Artificial Condition.m4b"),
                series = "Murderbot Diaries",
            ),
        )
    }

    @Test
    fun explicitNumberFallsBackToStoredTitleWhenFilenameStatesNothing() {
        assertEquals(
            5,
            BookSequence.explicitNumberOf(
                title = "Book 005 - Network Effect",
                sourcePaths = emptyList(),
            ),
        )
    }

    @Test
    fun explicitNumberStripsTheSeriesPrefixFromFilenameStems() {
        assertEquals(
            1,
            BookSequence.explicitNumberOf(
                title = "Repeated Embedded Title",
                sourcePaths = listOf("/Audiobooks/Murderbot Diaries 01 - All Systems Red.m4b"),
                series = "Murderbot Diaries",
            ),
        )
    }

    @Test
    fun explicitNumberDecodesUrlEncodedSafPaths() {
        assertEquals(
            4,
            BookSequence.explicitNumberOf(
                title = "Repeated",
                sourcePaths = listOf(
                    "content://media/document/Audiobooks%2FSeries%2F04%20-%20Exit%20Strategy.m4b",
                ),
                series = "Series",
            ),
        )
    }

    @Test
    fun explicitNumberIgnoresMultiFileStemsAndUnstatedNumbers() {
        assertNull(
            BookSequence.explicitNumberOf(
                title = "Children of Time",
                sourcePaths = listOf("/a/1.mp3", "/b/2.mp3"),
            ),
        )
        assertNull(
            BookSequence.explicitNumberOf(
                title = "Children of Memory",
                sourcePaths = listOf("/Audiobooks/Series/Children of Memory.m4b"),
                series = "Series",
            ),
        )
    }

    @Test
    fun splitByStatedSequenceOrdersNumbersAscendingAndKeepsTheRestInInputOrder() {
        data class Book(val name: String, val number: Int?)

        val (numbered, rest) = BookSequence.splitByStatedSequence(
            listOf(
                Book("Children of Memory", null),
                Book("Children of Time", 1),
                Book("Children of Ruin", 2),
                Book("Standalone", null),
            ),
        ) { it.number }

        assertEquals(listOf("Children of Time", "Children of Ruin"), numbered.map { it.name })
        assertEquals(listOf("Children of Memory", "Standalone"), rest.map { it.name })
    }

    @Test
    fun stripSeriesPrefixOnlyRemovesWholeNameBoundaries() {
        assertEquals(
            "01 - All Systems Red",
            BookSequence.stripSeriesPrefix("Murderbot Diaries 01 - All Systems Red", "Murderbot Diaries"),
        )
        assertEquals(
            "Murderbot DiariesOmnibus",
            BookSequence.stripSeriesPrefix("Murderbot DiariesOmnibus", "Murderbot Diaries"),
        )
        assertEquals(
            "Unrelated 01 - Title",
            BookSequence.stripSeriesPrefix("Unrelated 01 - Title", "Murderbot Diaries"),
        )
    }
}
