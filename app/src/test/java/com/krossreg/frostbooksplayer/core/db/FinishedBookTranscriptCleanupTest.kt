package com.krossreg.frostbooksplayer.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Finishing a book discards its Listen & Read transcription data, which is a derived cache that
 * a finished book will never use again. Runs against a real in-memory database so the DELETE
 * statements are executed rather than merely called.
 */
@RunWith(RobolectricTestRunner::class)
class FinishedBookTranscriptCleanupTest {

    private lateinit var database: AudioDatabase
    private lateinit var books: AudiobookDao
    private lateinit var listenRead: ListenReadDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AudioDatabase::class.java,
        ).allowMainThreadQueries().build()
        books = database.getAudioBookDao()
        listenRead = database.getListenReadDao()
    }

    @After
    fun tearDown() = database.close()

    private fun seedBook(audioBookId: Long) = runBlocking {
        books.insert(
            AudioBookEntity(
                name = "A Wizard of Earthsea",
                author = "Ursula K. Le Guin",
                narrator = "",
                year = "1968",
                source = "content://tree/$audioBookId",
                genre = "",
                currentIndex = 0,
                image = ByteArray(0),
                imageURL = "",
                audioBookId = audioBookId,
                addedOn = 0L,
                isFinished = false,
            )
        )
    }

    private fun seedTranscription(audioBookId: Long, ebookRowId: Int = 1) = runBlocking {
        listenRead.upsertLink(ListenReadLinkEntity(audioBookId, ebookRowId))
        repeat(3) { chapter ->
            listenRead.upsertTranscript(
                ListenReadTranscriptEntity(
                    audioBookId = audioBookId,
                    audioChapterIndex = chapter,
                    segmentStartMs = 0L,
                    segmentEndMs = 12_000L,
                    chapterFingerprint = "fp",
                    modelRevision = "rev",
                    transcript = "the word of unbinding",
                    confidence = 0.9f,
                )
            )
            listenRead.upsertChapterState(
                ListenReadChapterStateEntity(
                    audioBookId = audioBookId,
                    audioChapterIndex = chapter,
                    chapterFingerprint = "fp",
                    modelRevision = "rev",
                    state = "COMPLETE",
                )
            )
        }
    }

    private fun transcriptCount(audioBookId: Long, chapters: Int = 3): Int = runBlocking {
        (0 until chapters).sumOf { listenRead.getTranscripts(audioBookId, it).size }
    }

    private fun chapterStateCount(audioBookId: Long, chapters: Int = 3): Int = runBlocking {
        (0 until chapters).count { listenRead.getChapterState(audioBookId, it) != null }
    }

    @Test
    fun finishingABookDiscardsItsTranscriptsAndChapterState() = runBlocking {
        seedBook(7L)
        seedTranscription(7L)
        assertEquals(3, transcriptCount(7L))
        assertEquals(3, chapterStateCount(7L))

        books.setBookFinished(7L, true)

        assertTrue("book should be finished", books.isBookFinished(7L) == true)
        assertEquals("transcripts should be gone", 0, transcriptCount(7L))
        assertEquals("chapter state should be gone", 0, chapterStateCount(7L))
    }

    @Test
    fun theEbookLinkSurvivesSoRestartingTheBookStillFollowsAlong() = runBlocking {
        seedBook(7L)
        seedTranscription(7L, ebookRowId = 42)

        books.setBookFinished(7L, true)

        // The link is a user decision, not derived data: only the regenerable cache is dropped.
        assertNotNull("linked ebook should survive finishing", listenRead.getLink(7L))
        assertEquals(42, listenRead.getLink(7L)?.ebookRowId)
    }

    @Test
    fun markingABookUnfinishedLeavesTranscriptionDataAlone() = runBlocking {
        seedBook(7L)
        seedTranscription(7L)

        books.setBookFinished(7L, false)

        assertFalse("book should not be finished", books.isBookFinished(7L) == true)
        assertEquals(3, transcriptCount(7L))
        assertEquals(3, chapterStateCount(7L))
    }

    @Test
    fun onlyTheFinishedBooksTranscriptionDataIsRemoved() = runBlocking {
        seedBook(7L)
        seedBook(8L)
        seedTranscription(7L)
        seedTranscription(8L, ebookRowId = 2)

        books.setBookFinished(7L, true)

        assertEquals(0, transcriptCount(7L))
        assertEquals("the other book must be untouched", 3, transcriptCount(8L))
        assertEquals(3, chapterStateCount(8L))
    }

    @Test
    fun theStartupSweepCatchesBooksFinishedBeforeThisBehaviourExisted() = runBlocking {
        seedBook(7L)
        seedBook(8L)
        seedTranscription(7L)
        seedTranscription(8L, ebookRowId = 2)
        // Finished the old way, so nothing cleaned up at the time.
        books.updateFinishedStatus(7L, true)

        val removed = books.purgeTranscriptsForFinishedBooks()

        assertEquals("3 transcripts + 3 chapter states", 6, removed)
        assertEquals(0, transcriptCount(7L))
        assertEquals(0, chapterStateCount(7L))
        assertEquals("the unfinished book keeps its data", 3, transcriptCount(8L))
        assertNotNull("and the finished book keeps its ebook link", listenRead.getLink(7L))
    }

    @Test
    fun theStartupSweepIsANoOpWhenNothingIsFinished() = runBlocking {
        seedBook(8L)
        seedTranscription(8L)

        assertEquals(0, books.purgeTranscriptsForFinishedBooks())
        assertEquals(3, transcriptCount(8L))
    }

    @Test
    fun finishingABookWithNoTranscriptionDataIsHarmless() = runBlocking {
        seedBook(9L)

        books.setBookFinished(9L, true)

        assertTrue(books.isBookFinished(9L) == true)
        assertEquals(0, transcriptCount(9L))
    }
}
