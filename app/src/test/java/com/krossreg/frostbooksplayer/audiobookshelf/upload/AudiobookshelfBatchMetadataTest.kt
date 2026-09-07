package com.krossreg.frostbooksplayer.audiobookshelf.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiobookshelfBatchMetadataTest {

    @Test
    fun repeatedEmbeddedTitlesUseEachPhysicalFilename() {
        val sourceTitles = listOf(
            "01 - All Systems Red",
            "02 - Artificial Condition",
            "03 - Rogue Protocol",
            "04 - Exit Strategy",
            "05 - Network Effect",
            "06 - Fugitive Telemetry",
        )
        val requests = resolveAbsBatchUploadBooks(
            candidates = sourceTitles.reversed().mapIndexed { index, sourceTitle ->
                AbsBatchUploadCandidate(
                    audioBookId = index.toLong(),
                    title = "All Systems Red",
                    author = "Martha Wells",
                    sourcePaths = listOf(
                        "content://media/document/Audiobooks%2FMurderbot%20Diaries%2F$sourceTitle.m4b",
                    ),
                )
            },
            seriesName = "Murderbot Diaries",
        )

        assertEquals(
            sourceTitles.map { "Book ${it.substringBefore(" - ")} - ${it.substringAfter(" - ")}" },
            requests.map { it.title },
        )
        assertEquals(List(6) { "Murderbot Diaries" }, requests.map { it.series })
        assertEquals(6, requests.map { it.title }.distinct().size)
        assertTrue(requests.all { it.author == "Martha Wells" })
    }

    @Test
    fun uniqueEmbeddedTitlesKeepTheirOwnTitleAndUseFilenameSequence() {
        val requests = resolveAbsBatchUploadBooks(
            candidates = listOf(
                AbsBatchUploadCandidate(
                    audioBookId = 2,
                    title = "Artificial Condition",
                    author = "Martha Wells",
                    sourcePaths = listOf("/Audiobooks/Murderbot Diaries/02 - ignored filename.m4b"),
                ),
                AbsBatchUploadCandidate(
                    audioBookId = 1,
                    title = "All Systems Red",
                    author = "Martha Wells",
                    sourcePaths = listOf("/Audiobooks/Murderbot Diaries/01 - ignored filename.m4b"),
                ),
            ),
            seriesName = "Murderbot Diaries",
        )

        assertEquals(
            listOf("Book 01 - All Systems Red", "Book 02 - Artificial Condition"),
            requests.map { it.title },
        )
    }

    @Test
    fun existingBookPrefixIsCanonicalizedWithoutDuplication() {
        val request = resolveAbsBatchUploadBooks(
            candidates = listOf(
                AbsBatchUploadCandidate(
                    audioBookId = 5,
                    title = "Book 005 - Network Effect",
                    author = "Martha Wells",
                    sourcePaths = emptyList(),
                ),
            ),
            seriesName = "Murderbot Diaries",
        ).single()

        assertEquals("Book 005 - Network Effect", request.title)
    }

    @Test
    fun nestedCollectionUsesEachBooksOwnSeriesAndRestartsNumbering() {
        val requests = resolveAbsBatchUploadBooks(
            candidates = listOf(
                AbsBatchUploadCandidate(
                    audioBookId = 2,
                    title = "Second Series Book",
                    author = "An Author",
                    sourcePaths = listOf("/Audiobooks/Second Series/01 - Second Series Book.m4b"),
                    series = "Second Series",
                ),
                AbsBatchUploadCandidate(
                    audioBookId = 1,
                    title = "First Series Book",
                    author = "An Author",
                    sourcePaths = listOf("/Audiobooks/First Series/01 - First Series Book.m4b"),
                    series = "First Series",
                ),
            ),
            seriesName = "Parent Collection",
        )

        assertEquals(listOf("First Series", "Second Series"), requests.map { it.series })
        assertEquals(
            listOf("Book 01 - First Series Book", "Book 01 - Second Series Book"),
            requests.map { it.title },
        )
    }

    @Test
    fun rootBookWithoutSeriesKeepsItsPlainTitle() {
        val request = resolveAbsBatchUploadBooks(
            candidates = listOf(
                AbsBatchUploadCandidate(
                    audioBookId = 9,
                    title = "Standalone Book",
                    author = "An Author",
                    sourcePaths = listOf("/Audiobooks/Standalone Book.m4b"),
                ),
            ),
            seriesName = "",
        ).single()

        assertEquals("Standalone Book", request.title)
        assertEquals("", request.series)
    }
}
