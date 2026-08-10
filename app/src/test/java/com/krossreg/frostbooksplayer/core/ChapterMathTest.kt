package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.ChapterMath
import org.junit.Assert.*
import org.junit.Test

class ChapterMathTest {

    @Test
    fun `chapter identity never crosses audiobook boundaries`() {
        val oldBookChapter = makeFile(index = 3, durationSecs = 30f).apply {
            audioBookId = 10L
            path = "content://provider/shared"
            startTimeMs = 90_000L
            name = "Chapter 4"
        }
        val newBookChapter = oldBookChapter.copy(audioBookId = 11L)

        assertFalse(ChapterMath.representsSameChapter(oldBookChapter, newBookChapter))
    }

    private fun makeFile(
        index: Int = 0,
        path: String = "track_$index.m4b",
        durationSecs: Float = 300f,
        elapsedSecs: Float = 0f,
        startTimeMs: Long = 0L
    ) = AudioFile(
        id = index.toLong(),
        index = index,
        path = path,
        name = "Chapter $index",
        durationinSecs = durationSecs,
        elapsedSeconds = elapsedSecs,
        audioBookId = 1L,
        startTimeMs = startTimeMs,
        size = 1024L,
        artist = "Author",
        album = "Book",
        cover = null
    )

    @Test
    fun `calculateTotalDuration sums all file durations`() {
        val files = listOf(
            makeFile(0, "a.m4b", 300f),
            makeFile(1, "b.m4b", 200f),
            makeFile(2, "c.m4b", 100f)
        )
        assertEquals(600f, ChapterMath.calculateTotalDuration(files))
    }

    @Test
    fun `same physical file with new automatic boundaries is a different chapter layout`() {
        val soleFile = listOf(makeFile(0, "book.m4b", 5_400F, startTimeMs = 0L))
        val automaticChapters = listOf(
            makeFile(0, "book.m4b", 1_800F, startTimeMs = 0L),
            makeFile(1, "book.m4b", 1_800F, startTimeMs = 1_800_000L),
            makeFile(2, "book.m4b", 1_800F, startTimeMs = 3_600_000L),
        )

        assertFalse(ChapterMath.hasSameChapterLayout(soleFile, automaticChapters))
        assertTrue(ChapterMath.hasSameChapterLayout(automaticChapters, automaticChapters.map { it.copy() }))
    }

    @Test
    fun `calculateTotalDuration returns zero for empty list`() {
        assertEquals(0f, ChapterMath.calculateTotalDuration(emptyList()))
    }

    @Test
    fun `effective total duration uses player duration for invalid sole chapter`() {
        val file = makeFile(durationSecs = 0f)

        assertEquals(
            7_200f,
            ChapterMath.calculateEffectiveTotalDuration(listOf(file), file, 7_200f)
        )
    }

    @Test
    fun `effective total duration keeps valid scanned sole chapter duration`() {
        val file = makeFile(durationSecs = 300f)

        assertEquals(
            300f,
            ChapterMath.calculateEffectiveTotalDuration(listOf(file), file, 7_200f)
        )
    }

    @Test
    fun `effective total duration does not treat physical M4B duration as one chapter duration`() {
        val first = makeFile(0, "book.m4b", durationSecs = 0f, startTimeMs = 0L)
        val second = makeFile(1, "book.m4b", durationSecs = 300f, startTimeMs = 300_000L)

        assertEquals(
            300f,
            ChapterMath.calculateEffectiveTotalDuration(listOf(first, second), first, 7_200f)
        )
    }

    @Test
    fun `calculateTotalElapsed sums previous chapters plus current offset`() {
        val files = listOf(
            makeFile(0, "a.m4b", 300f, 300f),
            makeFile(1, "b.m4b", 200f, 50f),
            makeFile(2, "c.m4b", 100f, 0f)
        )
        // Chapter 1: previous total = 300, current offset = 50
        val total = ChapterMath.calculateTotalElapsed(files, files[1], 50f)
        assertEquals(350f, total)
    }

    @Test
    fun `calculateTotalElapsed returns offset for unknown file`() {
        val files = listOf(makeFile())
        val unknown = makeFile(99, "unknown.m4b")
        assertEquals(10f, ChapterMath.calculateTotalElapsed(files, unknown, 10f))
    }

    @Test
    fun `seekToChapter maps to correct chapter and offset`() {
        val files = listOf(
            makeFile(0, "ch1.m4b", 300f),
            makeFile(1, "ch2.m4b", 200f),
            makeFile(2, "ch3.m4b", 100f)
        )
        // Seek to 350s — should be in chapter 2 at offset 50s
        val result = ChapterMath.seekToChapter(files, 350f)
        assertNotNull(result)
        assertEquals(1, result!!.first)
        assertEquals(50f, result.second)
    }

    @Test
    fun `seekToChapter clamps beyond last chapter`() {
        val files = listOf(makeFile(0, "ch1.m4b", 300f))
        val result = ChapterMath.seekToChapter(files, 500f)
        assertNotNull(result)
        assertEquals(0, result!!.first)
        assertEquals(300f, result.second)
    }

    @Test
    fun `seekToChapter returns null for empty files`() {
        assertNull(ChapterMath.seekToChapter(emptyList(), 100f))
    }

    @Test
    fun `allChaptersFinished true when all fully played`() {
        val files = listOf(
            makeFile(0, "a.m4b", 300f, 300f),
            makeFile(1, "b.m4b", 200f, 200f)
        )
        assertTrue(ChapterMath.allChaptersFinished(files))
    }

    @Test
    fun `allChaptersFinished false when any chapter has remaining time`() {
        val files = listOf(
            makeFile(0, "a.m4b", 300f, 300f),
            makeFile(1, "b.m4b", 200f, 50f)
        )
        assertFalse(ChapterMath.allChaptersFinished(files))
    }
}
