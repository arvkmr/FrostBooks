package com.krossreg.frostbooksplayer.core.listenread

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.ListenReadChapterStateEntity
import com.krossreg.frostbooksplayer.core.db.ListenReadTranscriptEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ListenReadDaoTest {
    private lateinit var database: AudioDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AudioDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun `relink clears alignment but retains reusable transcript`() = runBlocking {
        val dao = database.getListenReadDao()
        dao.setLink(42, 7)
        dao.upsertTranscript(transcript(alignedEbook = 7))

        dao.setLink(42, 8)

        val retained = dao.getTranscripts(42, 0).single()
        assertEquals("the reusable raw words", retained.transcript)
        assertNull(retained.alignedEbookRowId)
        assertNull(retained.paragraphStart)
        assertEquals(8, dao.getLink(42)?.ebookRowId)
    }

    @Test
    fun `unlinking deleted ebook retains raw transcript`() = runBlocking {
        val dao = database.getListenReadDao()
        dao.setLink(42, 7)
        dao.upsertTranscript(transcript(alignedEbook = 7))

        dao.unlinkEbook(7)

        assertNull(dao.getLink(42))
        assertEquals(1, dao.getTranscripts(42, 0).size)
        assertNull(dao.getTranscripts(42, 0).single().alignedEbookRowId)
    }

    @Test
    fun `audiobook cleanup removes link transcript and state`() = runBlocking {
        val dao = database.getListenReadDao()
        dao.setLink(42, 7)
        dao.upsertTranscript(transcript(alignedEbook = 7))

        dao.deleteForAudiobook(42)

        assertNull(dao.getLink(42))
        assertEquals(emptyList<ListenReadTranscriptEntity>(), dao.getTranscripts(42, 0))
    }

    @Test
    fun `chapter pruning keeps current previous future and other books`() = runBlocking {
        val dao = database.getListenReadDao()
        dao.setLink(42, 7)
        for (audioBookId in listOf(42L, 99L)) {
            repeat(5) { chapter ->
                dao.upsertTranscript(transcript(alignedEbook = 7, chapter = chapter, audioBookId = audioBookId))
                dao.upsertChapterState(
                    ListenReadChapterStateEntity(
                        audioBookId = audioBookId,
                        audioChapterIndex = chapter,
                        chapterFingerprint = "fingerprint",
                        modelRevision = ListenReadConfig.MODEL_REVISION,
                        state = ListenReadChapterStatus.COMPLETE.name,
                    ),
                )
            }
        }

        val oldestChapterToKeep = ListenReadCacheRetention.oldestChapterToKeep(currentChapterIndex = 3)
        assertEquals(4, dao.pruneCacheBeforeChapter(42, oldestChapterToKeep))

        for (chapter in 0..1) {
            assertEquals(emptyList<ListenReadTranscriptEntity>(), dao.getTranscripts(42, chapter))
            assertNull(dao.getChapterState(42, chapter))
        }
        for (chapter in 2..4) {
            assertEquals(1, dao.getTranscripts(42, chapter).size)
            assertEquals(ListenReadChapterStatus.COMPLETE.name, dao.getChapterState(42, chapter)?.state)
        }
        // The link is user state, and another audiobook's cache is outside this prune.
        assertEquals(7, dao.getLink(42)?.ebookRowId)
        for (chapter in 0..4) assertEquals(1, dao.getTranscripts(99, chapter).size)
    }

    private fun transcript(
        alignedEbook: Int,
        chapter: Int = 0,
        audioBookId: Long = 42,
    ) = ListenReadTranscriptEntity(
        audioBookId = audioBookId,
        audioChapterIndex = chapter,
        segmentStartMs = 0,
        segmentEndMs = 12_000,
        chapterFingerprint = "fingerprint",
        modelRevision = ListenReadConfig.MODEL_REVISION,
        transcript = "the reusable raw words",
        confidence = 0.8f,
        alignedEbookRowId = alignedEbook,
        ebookChapterIndex = 0,
        paragraphStart = 10,
        paragraphEnd = 50,
        matchScore = 0.8f,
    )
}
