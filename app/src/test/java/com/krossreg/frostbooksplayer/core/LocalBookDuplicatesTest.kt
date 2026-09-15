package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.db.*
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalBookDuplicatesTest {
    @Test fun `local scan preserves every remote book with an empty source`() {
        val remote = (1..629).map { book(-it.toLong(), "", MediaOrigin.AUDIOBOOKSHELF) }
        val local = book(1, "content://library/book")
        assertEquals(emptyList<AudioBookAndFiles>(), findDuplicateLocalBooks(remote + local))
    }

    @Test fun `only repeated known local sources are duplicates`() {
        val first = book(1, "content://library/book")
        val duplicate = book(2, first.book.source)
        val remote = book(-1, first.book.source, MediaOrigin.AUDIOBOOKSHELF)
        val detachedDownload = book(-2, first.book.source).apply {
            book.remoteProfileId = "server"
            book.remoteItemId = "downloaded"
        }
        val unknown = listOf(book(3, ""), book(4, ""), book(5, " "), book(6, " "))
        assertEquals(listOf(duplicate), findDuplicateLocalBooks(
            listOf(remote, detachedDownload, first, duplicate, book(7, "content://library/other")) + unknown,
        ))
    }

    private fun book(id: Long, source: String, origin: String = MediaOrigin.LOCAL) = AudioBookAndFiles(
        AudioBookEntity(
            name = "Book $id", author = "", narrator = "", year = "", source = source,
            genre = "", currentIndex = 0, image = byteArrayOf(), imageURL = "",
            audioBookId = id, addedOn = 0, isFinished = false, origin = origin,
        ),
        emptyList(),
    )
}
