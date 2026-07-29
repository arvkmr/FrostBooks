package com.krossreg.frostbooksplayer.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudiobookDaoTest {

    private lateinit var database: AudioDatabase
    private lateinit var dao: AudiobookDao
    private lateinit var fileDao: AudioFileDao
    private lateinit var bookmarkDao: BookmarkDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AudioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.getAudioBookDao()
        fileDao = database.getAudioFileDao()
        bookmarkDao = database.getBookmarkDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `deleting duplicate with stable shared id preserves chapters`() = runBlocking {
        val stableId = 42L
        dao.insertBookAndFiles(
            book(stableId),
            listOf(file(stableId, "content://library/book.m4b")),
        )
        dao.insert(book(stableId))

        val duplicate = dao.getAllAudioBooksSync().maxBy { it.book.id }
        dao.deleteDuplicateBook(duplicate.book)

        val remaining = dao.getAllAudioBooksSync()
        assertEquals(1, remaining.size)
        assertEquals(1, remaining.single().bookFiles.size)
    }

    @Test
    fun `deleting legacy duplicate with distinct id removes only its chapters`() = runBlocking {
        dao.insertBookAndFiles(book(1L), listOf(file(1L, "content://library/keep.m4b")))
        dao.insertBookAndFiles(book(2L), listOf(file(2L, "content://library/duplicate.m4b")))

        val duplicate = dao.getAllAudioBooksSync().single { it.book.audioBookId == 2L }
        dao.deleteDuplicateBook(duplicate.book)

        val remaining = dao.getAllAudioBooksSync()
        assertEquals(1, remaining.size)
        assertEquals(1L, remaining.single().book.audioBookId)
        assertEquals(1, remaining.single().bookFiles.size)
        assertEquals(emptyList<AudioBookFileEntity>(), fileDao.getAudioFilesSync("2"))
    }

    @Test
    fun `deleting unusable import removes book and chapters together`() = runBlocking {
        dao.insertBookAndFiles(book(7L), listOf(file(7L, "content://library/broken.m4b")))

        dao.deleteBookAndFiles(dao.getAudioBookSync(7L)!!.book)

        assertEquals(emptyList<AudioBookAndFiles>(), dao.getAllAudioBooksSync())
        assertEquals(emptyList<AudioBookFileEntity>(), fileDao.getAudioFilesSync("7"))
    }

    @Test
    fun `replacing chapter layout updates bookmarks in the same transaction`() = runBlocking {
        val audioBookId = 9L
        dao.insertBookAndFiles(book(audioBookId), listOf(file(audioBookId, "content://library/book.m4b")))
        val bookmarkId = bookmarkDao.insert(
            BookmarkEntity(
                audioBookId = audioBookId,
                audioFileId = "content://library/book.m4b",
                timestamp = 2_000F,
            ),
        )
        val replacementFiles = listOf(
            file(audioBookId, "content://library/book.m4b").copy(index = 0, durationInSecs = 1_800F),
            file(audioBookId, "content://library/book.m4b").copy(index = 1, durationInSecs = 1_800F),
        )
        val remappedBookmark = bookmarkDao.getBookmarksForBookSync(audioBookId).single().copy(
            id = bookmarkId,
            chapterIndex = 1,
            timestamp = 200F,
        )

        dao.replaceBookMetadataFilesAndBookmarks(
            audioBookEntity = dao.getAudioBookSync(audioBookId)!!.book,
            files = replacementFiles,
            bookmarks = listOf(remappedBookmark),
        )

        assertEquals(2, dao.getAudioBookSync(audioBookId)!!.bookFiles.size)
        assertEquals(remappedBookmark, bookmarkDao.getBookmarksForBookSync(audioBookId).single())
    }

    private fun book(audioBookId: Long) = AudioBookEntity(
        name = "Book",
        author = "Author",
        narrator = "Narrator",
        year = "2026",
        source = "content://library/book",
        genre = "Fiction",
        currentIndex = 0,
        image = ByteArray(0),
        imageURL = "",
        audioBookId = audioBookId,
        isLiked = false,
        addedOn = 1L,
        isFinished = false,
    )

    private fun file(audioBookId: Long, path: String) = AudioBookFileEntity(
        audioBookId = audioBookId,
        index = 0,
        path = path,
        name = "Chapter 1",
        durationInSecs = 60F,
        elapsedSeconds = 0F,
        size = 1L,
    )
}
