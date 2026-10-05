package com.krossreg.frostbooksplayer.audiobookshelf.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudiobookshelfPendingMutationTest {
    private lateinit var database: AudioDatabase
    private lateinit var dao: AudiobookshelfDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AudioDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = database.getAudiobookshelfDao()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun playbackFailuresKeepOnlyNewestCheckpointPerBook() = runBlocking {
        dao.enqueueMutation(mutation("item-a", "PROGRESS_UPDATE", "old", createdAt = 1L))
        dao.enqueueMutation(mutation("item-a", "PROGRESS_UPDATE", "newer", createdAt = 2L))
        dao.enqueueMutation(mutation("item-a", "LOCAL_SESSION_SYNC", "newest", createdAt = 3L))
        dao.enqueueMutation(mutation("item-a", "BOOKMARK_CREATE", "bookmark", createdAt = 4L))
        dao.enqueueMutation(mutation("item-b", "PROGRESS_UPDATE", "other", createdAt = 5L))

        dao.deleteSupersededPlaybackProgress()

        val compacted = dao.pendingMutations(Long.MAX_VALUE)
        assertEquals(
            setOf("newest", "bookmark", "other"),
            compacted.map { it.payloadJson }.toSet(),
        )

        dao.replacePendingPlaybackProgress(
            mutation("item-a", "LOCAL_SESSION_SYNC", "replacement", createdAt = 6L),
        )

        val replaced = dao.pendingMutations(Long.MAX_VALUE)
        assertEquals(
            setOf("replacement", "bookmark", "other"),
            replaced.map { it.payloadJson }.toSet(),
        )
    }

    private fun mutation(
        itemId: String,
        type: String,
        payload: String,
        createdAt: Long,
    ) = AbsPendingMutationEntity(
        profileId = "profile",
        itemId = itemId,
        mutationType = type,
        payloadJson = payload,
        createdAt = createdAt,
    )
}
