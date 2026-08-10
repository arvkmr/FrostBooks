package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.FolderClassifier
import org.junit.Assert.*
import org.junit.Test

class FolderClassifierTest {

    // ── looksLikeSeries ──────────────────────────────────────────────────

    @Test
    fun `distinct album tags indicate series`() {
        assertTrue(
            FolderClassifier.looksLikeSeries(
            listOf("The Witcher 1", "The Witcher 2", "The Witcher 3"),
            listOf(3600000L, 3600000L, 3600000L)
        ))
    }

    @Test
    fun `same album tag is not a series by albums`() {
        assertFalse(
            FolderClassifier.looksLikeSeries(
            listOf("Great Expectations", "Great Expectations"),
            listOf(1800000L, 1800000L)
        ))
    }

    @Test
    fun `long average duration indicates series`() {
        // Each file 5h → avg 5h > 3h threshold
        assertTrue(
            FolderClassifier.looksLikeSeries(
            listOf(null, null, null),
            listOf(5 * 3600000L, 5 * 3600000L, 5 * 3600000L)
        ))
    }

    @Test
    fun `short files are not a series by duration`() {
        assertFalse(
            FolderClassifier.looksLikeSeries(
            listOf(null, null),
            listOf(3600000L, 3600000L)  // 1h each
        ))
    }

    @Test
    fun `single file is not a series`() {
        assertFalse(
            FolderClassifier.looksLikeSeries(
            listOf("Some Book"),
            listOf(3600000L)
        ))
    }

    // ── classifyFolder ───────────────────────────────────────────────────

    @Test
    fun `empty folder is empty`() {
        assertEquals(
            FolderClassifier.FolderType.EMPTY,
            FolderClassifier.classifyFolder(emptyList(), emptyList()))
    }

    @Test
    fun `single whole M4B is a book`() {
        assertEquals(
            FolderClassifier.FolderType.BOOK,
            FolderClassifier.classifyFolder(
                listOf("book.m4b"),
                listOf(FolderClassifier.M4bVote("book.m4b", isPart = false))
            ))
    }

    @Test
    fun `single part M4B is a collection`() {
        assertEquals(
            FolderClassifier.FolderType.COLLECTION,
            FolderClassifier.classifyFolder(
                listOf("Part 1.m4b"),
                listOf(FolderClassifier.M4bVote("Part 1.m4b", isPart = true))
            ))
    }

    @Test
    fun `multiple M4Bs that are a series is a collection`() {
        assertEquals(
            FolderClassifier.FolderType.COLLECTION,
            FolderClassifier.classifyFolder(
                listOf("book1.m4b", "book2.m4b", "book3.m4b"),
                listOf(
                    FolderClassifier.M4bVote("book1.m4b", isPart = false),
                    FolderClassifier.M4bVote("book2.m4b", isPart = false),
                    FolderClassifier.M4bVote("book3.m4b", isPart = false),
                ),
                isSeries = true
            ))
    }

    @Test
    fun `multiple M4Bs with majority part vote is a book`() {
        assertEquals(
            FolderClassifier.FolderType.BOOK,
            FolderClassifier.classifyFolder(
                listOf("part1.m4b", "part2.m4b", "part3.m4b"),
                listOf(
                    FolderClassifier.M4bVote("part1.m4b", isPart = true),
                    FolderClassifier.M4bVote("part2.m4b", isPart = true),
                    FolderClassifier.M4bVote("part3.m4b", isPart = false),
                )
            ))
    }

    @Test
    fun `single non-M4B long audio is a book`() {
        assertEquals(
            FolderClassifier.FolderType.BOOK,
            FolderClassifier.classifyFolder(
                listOf("lecture.mp3"),
                emptyList(),
                isLongSingleFile = true
            ))
    }

    @Test
    fun `multiple non-M4B with part names is a book`() {
        assertEquals(
            FolderClassifier.FolderType.BOOK,
            FolderClassifier.classifyFolder(
                listOf("Chapter 1.mp3", "Chapter 2.mp3"),
                emptyList()
            ))
    }

    @Test
    fun `multiple non-M4B not a series is a book`() {
        assertEquals(
            FolderClassifier.FolderType.BOOK,
            FolderClassifier.classifyFolder(
                listOf("track1.mp3", "track2.mp3"),
                emptyList(),
                isSeries = false
            ))
    }
}
