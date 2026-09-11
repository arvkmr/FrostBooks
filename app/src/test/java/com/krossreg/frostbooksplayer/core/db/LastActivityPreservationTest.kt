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

/**
 * `lastActivity` is the signal behind the Home screen's "currently listening" card, and it is
 * purely local — the Audiobookshelf server has no concept of it.
 *
 * The catalog sync rebuilds a whole row from server data and carries local-only columns across by
 * reading the row first and passing the value back. If playback bumped `lastActivity` between
 * that read and the write, the bump was lost, and Home silently reverted to the previously played
 * book the moment playback paused (while playing, the card shows the live player state instead,
 * which is why it only appeared on pause).
 */
@RunWith(RobolectricTestRunner::class)
class LastActivityPreservationTest {

    private lateinit var database: AudioDatabase
    private lateinit var books: AudiobookDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AudioDatabase::class.java,
        ).allowMainThreadQueries().build()
        books = database.getAudioBookDao()
    }

    @After
    fun tearDown() = database.close()

    // @Update matches on the `id` primary key, not audioBookId, so a rebuild has to carry the
    // stored row id across exactly as AudiobookshelfCatalogRepository does (`id = old.book.id`).
    private fun rowId(audioBookId: Long): Int = runBlocking {
        books.getAudioBookSync(audioBookId)?.book?.id ?: 0
    }

    private fun entity(audioBookId: Long, lastActivity: Long, name: String = "Remote Book", id: Int = 0) =
        AudioBookEntity(
            id = id,
            name = name,
            author = "Author",
            narrator = "",
            year = "",
            source = "abs://$audioBookId",
            genre = "",
            currentIndex = 0,
            image = ByteArray(0),
            imageURL = "",
            audioBookId = audioBookId,
            addedOn = 1_000L,
            isFinished = false,
            lastActivity = lastActivity,
            origin = MediaOrigin.AUDIOBOOKSHELF,
        )

    private fun seed(audioBookId: Long, lastActivity: Long) = runBlocking {
        books.insert(entity(audioBookId, lastActivity))
    }

    private fun storedLastActivity(audioBookId: Long): Long = runBlocking {
        books.lastActivityOf(audioBookId) ?: -1L
    }

    @Test
    fun aCatalogSyncCannotUndoAPlaybackBump() = runBlocking {
        seed(7L, lastActivity = 100L)
        // Playback bumps it — this is what starting the book in Android Auto does.
        books.updateLastActivity(7L, 500L)

        // The sync read the row before that bump and writes the value it saw back.
        books.replaceBookMetadataAndFiles(
            entity(7L, lastActivity = 100L, name = "Refreshed", id = rowId(7L)),
            emptyList(),
        )

        assertEquals("the bump must survive the sync", 500L, storedLastActivity(7L))
        assertEquals("server metadata still applies", "Refreshed", books.getAudioBookSync(7L)?.book?.name)
    }

    @Test
    fun theMostRecentlyPlayedBookStillWinsAfterASync() = runBlocking {
        seed(7L, lastActivity = 900L)   // the old book
        seed(8L, lastActivity = 0L)     // the one just started in the car
        books.updateLastActivity(8L, 1_000L)

        books.replaceBookMetadataAndFiles(entity(8L, lastActivity = 0L, id = rowId(8L)), emptyList())

        val newest = listOf(7L, 8L).maxByOrNull { storedLastActivity(it) }
        assertEquals("Home would otherwise revert to the previous book", 8L, newest)
    }

    @Test
    fun aGenuineForwardMoveIsStillApplied() = runBlocking {
        seed(7L, lastActivity = 100L)

        books.replaceBookMetadataAndFiles(entity(7L, lastActivity = 800L, id = rowId(7L)), emptyList())

        assertEquals(800L, storedLastActivity(7L))
    }

    @Test
    fun theChapterRemapPathPreservesItToo() = runBlocking {
        seed(7L, lastActivity = 100L)
        books.updateLastActivity(7L, 500L)

        books.replaceBookMetadataFilesAndBookmarks(
            entity(7L, lastActivity = 100L, id = rowId(7L)),
            emptyList(),
            emptyList(),
        )

        assertEquals(500L, storedLastActivity(7L))
    }

    @Test
    fun raiseLastActivityNeverMovesItBackwards() = runBlocking {
        seed(7L, lastActivity = 500L)

        books.raiseLastActivity(7L, 200L)

        assertEquals(500L, storedLastActivity(7L))
    }
}
