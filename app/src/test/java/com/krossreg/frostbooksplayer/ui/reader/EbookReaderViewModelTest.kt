package com.krossreg.frostbooksplayer.ui.reader

import com.krossreg.frostbooksplayer.core.db.EbookDao
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import io.mockk.mockk
import com.krossreg.frostbooksplayer.core.ReadingActivitySyncCoordinator

class EbookReaderViewModelTest {

    @Test
    fun `test splitToSentences maps offsets correctly`() {
        val text = "This is a long sentence that should not be split but it is long enough to be a chunk. And another one here."

        val dummyDao = Proxy.newProxyInstance(
            EbookDao::class.java.classLoader,
            arrayOf(EbookDao::class.java)
        ) { _, _, _ -> null } as EbookDao

        val viewModel = EbookReaderViewModel(dummyDao, mockk<ReadingActivitySyncCoordinator>(relaxed = true))

        // Use reflection to access private splitToSentences
        val method: Method = EbookReaderViewModel::class.java.getDeclaredMethod(
            "splitToSentences",
            String::class.java,
            Int::class.java
        )
        method.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        val results = method.invoke(viewModel, text, 0) as List<EbookReaderViewModel.SentenceOffset>

        // Verify no characters are lost
        val reconstituted = results.joinToString("") { it.text }
        assertEquals(text, reconstituted)

        // Verify offsets match content
        for (res in results) {
            val chunkFromOriginal = text.substring(res.start, res.end)
            assertEquals("Chunk mismatch at ${res.start}-${res.end}", res.text, chunkFromOriginal)
        }
    }

    @Test
    fun `test splitToSentences with newlines`() {
        val text = "Sentence one.\nSentence two that is long enough to be its own chunk if we include whitespace."

        val dummyDao = Proxy.newProxyInstance(
            EbookDao::class.java.classLoader,
            arrayOf(EbookDao::class.java)
        ) { _, _, _ -> null } as EbookDao

        val viewModel = EbookReaderViewModel(dummyDao, mockk<ReadingActivitySyncCoordinator>(relaxed = true))

        val method: Method = EbookReaderViewModel::class.java.getDeclaredMethod(
            "splitToSentences",
            String::class.java,
            Int::class.java
        )
        method.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        val results = method.invoke(viewModel, text, 0) as List<EbookReaderViewModel.SentenceOffset>

        val reconstituted = results.joinToString("") { it.text }
        assertEquals(text, reconstituted)

        // Verify newlines are preserved
        var foundNewline = false
        for (res in results) {
            if (res.text.contains("\n")) foundNewline = true
        }
        assertTrue("Newline should be preserved in sentences", foundNewline)
    }
}
