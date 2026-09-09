package com.krossreg.frostbooksplayer.audiobookshelf.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /**
     * Regression (2026-09-07): a trilogy uploaded as one collection merged into a
     * single server item because every worker received the first book's title.
     * The resolver must produce one distinct title per book so each upload lands
     * in its own server folder. Regression (2026-09-08): the resolver numbered
     * unnumbered books alphabetically, putting actual book 1 ("Children of
     * Time") into a "Book 03" folder. Sequence numbers now come only from the
     * source; Audiobookshelf's match fills the real series order.
     */
    @Test
    fun trilogyUploadKeepsDistinctPlainTitlesWithoutFabricatedNumbers() {
        val books = listOf(
            Triple(6157833620053179551L, "Children of Memory", "Children of Memory.m4b"),
            Triple(3694772775033386080L, "Children of Time", "Children of Time.m4b"),
            Triple(4363939473422103306L, "Children of Ruin", "Children of Ruin.m4b"),
        )
        val requests = resolveAbsBatchUploadBooks(
            candidates = books.map { (id, title, file) ->
                AbsBatchUploadCandidate(
                    audioBookId = id,
                    title = title,
                    author = "Adrian Tchaikovsky",
                    sourcePaths = listOf("/Audiobooks/Children of Time Series/$title/$file"),
                    series = "Children of Time Series",
                )
            },
            seriesName = "Children of Time Series",
        )

        assertEquals(
            listOf("Children of Memory", "Children of Ruin", "Children of Time"),
            requests.map { it.title },
        )
        assertEquals(3, requests.map { it.title }.distinct().size)
        assertEquals(
            setOf(6157833620053179551L, 3694772775033386080L, 4363939473422103306L),
            requests.map { it.audioBookId }.toSet(),
        )

        requests.forEach { request ->
            val opf = buildAbsMetadataOpf(
                AbsLocalUploadMetadata(
                    audioBookId = request.audioBookId,
                    title = request.title,
                    author = request.author,
                    narrator = "",
                    publishedYear = "",
                    genres = "",
                    series = request.series,
                ),
            ).toString(Charsets.UTF_8)
            assertTrue(opf.contains("name=\"calibre:series\" content=\"Children of Time Series\""))
            assertFalse(opf.contains("calibre:series_index"))
        }
    }

    @Test
    fun identicalTitleAndFilenameGetDistinctSuffixesInsteadOfMerging() {
        val requests = resolveAbsBatchUploadBooks(
            candidates = listOf(
                AbsBatchUploadCandidate(
                    audioBookId = 1,
                    title = "Shared Title",
                    author = "An Author",
                    sourcePaths = listOf("/Audiobooks/Box Set/Shared Title/Shared Title.m4b"),
                    series = "Box Set",
                ),
                AbsBatchUploadCandidate(
                    audioBookId = 2,
                    title = "Shared Title",
                    author = "An Author",
                    sourcePaths = listOf("/Audiobooks/Box Set/Shared Title 2/Shared Title.m4b"),
                    series = "Box Set",
                ),
            ),
            seriesName = "Box Set",
        )

        assertEquals(listOf("Shared Title", "Shared Title (2)"), requests.map { it.title })
    }
}
