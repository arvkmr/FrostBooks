package com.krossreg.frostbooksplayer.ui.reader

import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import io.mockk.mockk
import com.krossreg.frostbooksplayer.core.ReadingActivitySyncCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.progress.AudiobookshelfProgressSynchronizer

class EbookReaderViewModelTest {

    private fun createViewModel(): EbookReaderViewModel {
        val dummyDao = Proxy.newProxyInstance(
            EbookDao::class.java.classLoader,
            arrayOf(EbookDao::class.java)
        ) { _, _, _ -> null } as EbookDao

        return EbookReaderViewModel(
            dummyDao,
            mockk<ReadingActivitySyncCoordinator>(relaxed = true),
            mockk<AudiobookshelfProgressSynchronizer>(relaxed = true),
        )
    }

    @Test
    fun `test splitToSentences maps offsets correctly`() {
        val text = "This is a long sentence that should not be split but it is long enough to be a chunk. And another one here."
        val viewModel = createViewModel()

        // Use reflection to access private splitToSentences
        val method: Method = EbookReaderViewModel::class.java.getDeclaredMethod(
            "splitToSentences",
            String::class.java,
            Int::class.java
        )
        method.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        val results = method.invoke(viewModel, text, 7) as List<EbookReaderViewModel.SentenceOffset>

        // Verify no characters are lost
        val reconstituted = results.joinToString("") { it.text }
        assertEquals(text, reconstituted)

        // Verify offsets match content
        for (res in results) {
            val chunkFromOriginal = text.substring(res.start, res.end)
            assertEquals("Chunk mismatch at ${res.start}-${res.end}", res.text, chunkFromOriginal)
            assertEquals("Sentence must retain its chapter-local identity", 7, res.chapterIndex)
        }
    }

    @Test
    fun `test splitToSentences with newlines`() {
        val text = "Sentence one.\nSentence two that is long enough to be its own chunk if we include whitespace."
        val viewModel = createViewModel()

        val method: Method = EbookReaderViewModel::class.java.getDeclaredMethod(
            "splitToSentences",
            String::class.java,
            Int::class.java
        )
        method.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        val results = method.invoke(viewModel, text, 3) as List<EbookReaderViewModel.SentenceOffset>

        val reconstituted = results.joinToString("") { it.text }
        assertEquals(text, reconstituted)

        // Verify newlines are preserved
        var foundNewline = false
        for (res in results) {
            if (res.text.contains("\n")) foundNewline = true
            assertEquals("Sentence must retain its chapter-local identity", 3, res.chapterIndex)
        }
        assertTrue("Newline should be preserved in sentences", foundNewline)
    }

    @Test
    fun `narration queue retains chapter-local identity across view recreation`() {
        val viewModel = createViewModel()
        val chapterFour = EbookReaderViewModel.SentenceOffset(
            text = "The final sentence in chapter four.",
            chapterIndex = 4,
            start = 120,
            end = 155
        )
        val chapterFive = EbookReaderViewModel.SentenceOffset(
            text = "The first sentence in chapter five.",
            chapterIndex = 5,
            start = 0,
            end = 35
        )

        viewModel.beginNarration(listOf(chapterFour, chapterFive))

        assertEquals(chapterFour, viewModel.consumeNarrationSentence(chapterFour.text))
        // The Fragment view is destroyed and recreated here. Its retained
        // ViewModel must still map the next callback to chapter five.
        assertEquals(chapterFive, viewModel.consumeNarrationSentence(chapterFive.text))
        assertEquals(chapterFive, viewModel.activeNarrationSentence())
    }

    @Test
    fun `clearing narration removes retained highlight state`() {
        val viewModel = createViewModel()
        val sentence = EbookReaderViewModel.SentenceOffset("Sentence", 3, 10, 18)
        viewModel.beginNarration(listOf(sentence))
        viewModel.consumeNarrationSentence(sentence.text)

        viewModel.clearNarration()

        assertEquals(null, viewModel.activeNarrationSentence())
        assertTrue(viewModel.pendingNarrationSentences().isEmpty())
    }

    @Test
    fun `listen read position preserves ebook activity ownership`() {
        val original = ebook(lastActivity = 4_000L)

        val updated = original.withReaderPosition(
            charOffset = 321,
            chapterIndex = 7,
            now = 9_000L,
            markAsCurrentBook = false,
        )

        assertEquals(321, updated.lastReadPosition)
        assertEquals(7, updated.lastReadChapter)
        assertEquals(4_000L, updated.lastActivity)
    }

    @Test
    fun `ordinary reader position marks ebook as current`() {
        val updated = ebook(lastActivity = 4_000L).withReaderPosition(
            charOffset = 12,
            chapterIndex = 2,
            now = 9_000L,
            markAsCurrentBook = true,
        )

        assertEquals(9_000L, updated.lastActivity)
    }

    @Test
    fun `listen read progress neither claims current book nor finishes ebook`() {
        val updated = ebook(lastActivity = 4_000L).withReaderProgress(
            bookPercent = 1f,
            charOffset = 999,
            chapterIndex = 10,
            now = 9_000L,
            markAsCurrentBook = false,
            reachedEnd = true,
        )

        assertEquals(1f, updated.progressPercent)
        assertEquals(999, updated.lastReadPosition)
        assertEquals(10, updated.lastReadChapter)
        assertEquals(4_000L, updated.lastActivity)
        assertEquals(false, updated.isFinished)
    }

    private fun ebook(lastActivity: Long) = EbookEntity(
        id = 1,
        name = "Linked ebook",
        author = "Author",
        path = "content://ebook",
        coverPath = "",
        addedOn = 1_000L,
        lastActivity = lastActivity,
    )
}
