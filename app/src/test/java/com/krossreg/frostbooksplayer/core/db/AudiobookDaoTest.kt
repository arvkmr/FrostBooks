package com.krossreg.frostbooksplayer.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.krossreg.frostbooksplayer.core.objects.CoverArtBackfill
import com.krossreg.frostbooksplayer.utils.SquareCoverArt
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AudiobookDaoTest {

    private lateinit var context: Context
    private lateinit var database: AudioDatabase
    private lateinit var dao: AudiobookDao
    private lateinit var fileDao: AudioFileDao
    private lateinit var bookmarkDao: BookmarkDao

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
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

        val duplicate = dao.getLibraryBooksSync().maxBy { it.book.id }.toAudioBookAndFiles()
        dao.deleteDuplicateBook(duplicate.book)

        val remaining = dao.getLibraryBooksSync()
        assertEquals(1, remaining.size)
        assertEquals(1, remaining.single().bookFiles.size)
    }

    @Test
    fun `deleting legacy duplicate with distinct id removes only its chapters`() = runBlocking {
        dao.insertBookAndFiles(book(1L), listOf(file(1L, "content://library/keep.m4b")))
        dao.insertBookAndFiles(book(2L), listOf(file(2L, "content://library/duplicate.m4b")))

        val duplicate = dao.getLibraryBooksSync().single { it.book.audioBookId == 2L }
            .toAudioBookAndFiles()
        dao.deleteDuplicateBook(duplicate.book)

        val remaining = dao.getLibraryBooksSync()
        assertEquals(1, remaining.size)
        assertEquals(1L, remaining.single().book.audioBookId)
        assertEquals(1, remaining.single().bookFiles.size)
        assertEquals(emptyList<AudioBookFileEntity>(), fileDao.getAudioFilesSync("2"))
    }

    @Test
    fun `deleting unusable import removes book and chapters together`() = runBlocking {
        dao.insertBookAndFiles(book(7L), listOf(file(7L, "content://library/broken.m4b")))

        dao.deleteBookAndFiles(dao.getAudioBookSync(7L)!!.book)

        assertEquals(emptyList<AudioBookLibraryAndFiles>(), dao.getLibraryBooksSync())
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

    @Test
    fun `library projection never materializes inline cover artwork`() = runBlocking {
        val inlineArtwork = ByteArray(512 * 1024) { 7 }
        dao.insert(
            book(81L).apply {
                image = inlineArtwork
            },
        )

        val lightweight = dao.getLibraryBooksSync().single().toAudioBookAndFiles()
        val full = dao.getAudioBookSync(81L)!!.book

        assertEquals(0, lightweight.book.image.size)
        assertEquals(full.imageURL, lightweight.book.imageURL)
        assertEquals(inlineArtwork.size, full.image.size)
    }

    @Test
    fun `file backed cover updates never retain duplicate artwork bytes`() = runBlocking {
        val audioBookId = 82L
        dao.insert(book(audioBookId))
        val repository = AudioRepository(
            audioBookDao = dao,
            audioFileDao = fileDao,
            bookmarkDao = bookmarkDao,
            collectionDao = database.getCollectionDao(),
            ebookDao = database.getEbookDao(),
        )

        repository.updateBookImage(
            audioBookId = audioBookId,
            image = ByteArray(512 * 1024) { 9 },
            imageURL = "/data/user/0/app/files/square_covers/82_v2.jpg",
        )

        val stored = dao.getAudioBookSync(audioBookId)!!.book
        assertEquals(0, stored.image.size)
        assertEquals(0, dao.getInlineArtworkCount())
    }

    @Test
    fun `backfill clears legacy bytes when the generated cover file already exists`() = runBlocking {
        val audioBookId = 83L
        val generatedCover = File(
            context.cacheDir,
            "audiobook_${audioBookId}_${System.nanoTime()}_${SquareCoverArt.FILE_VERSION}.jpg",
        ).apply { writeBytes(byteArrayOf(1)) }
        try {
            dao.insertUnchecked(
                book(audioBookId).apply {
                    image = ByteArray(512 * 1024) { 3 }
                    imageURL = generatedCover.absolutePath
                },
            )

            val result = CoverArtBackfill.run(context, database, overwrite = false)

            assertEquals(1, result.regenerated)
            assertEquals(0, dao.getInlineArtworkCount())
            assertEquals(0, dao.getAudioBookSync(audioBookId)!!.book.image.size)
        } finally {
            generatedCover.delete()
        }
    }

    @Test
    fun `collection lists exclude derived cover blobs and migration clears them`() = runBlocking {
        val collectionDao = database.getCollectionDao()
        val rowId = collectionDao.insertUnchecked(
            CollectionEntity(
                name = "Shelf",
                path = "collection://shelf",
                coverArt = ByteArray(512 * 1024) { 5 },
            ),
        )

        assertNull(collectionDao.getAllCollectionsSync().single().coverArt)
        assertEquals(512 * 1024, collectionDao.getCollectionById(rowId)!!.coverArt!!.size)
        assertEquals(1, collectionDao.clearDerivedCoverArt())
        assertNull(collectionDao.getCollectionById(rowId)!!.coverArt)

        val guardedRowId = collectionDao.insert(
            CollectionEntity(
                name = "Guarded",
                path = "collection://guarded",
                coverArt = ByteArray(128) { 1 },
            ),
        )
        assertNull(collectionDao.getCollectionById(guardedRowId)!!.coverArt)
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
