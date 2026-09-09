package com.krossreg.frostbooksplayer.audiobookshelf.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudiobookshelfItemLinkTest {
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

    private fun insertEbook(name: String, excluded: Boolean = false): Int = runBlocking {
        database.getEbookDao().insertEbook(
            EbookEntity(
                name = name,
                author = "Author",
                path = "/$name.epub",
                coverPath = "",
                isExcluded = excluded,
            )
        ).toInt()
    }

    @Test
    fun `ebookForAudiobook returns the catalog-associated ebook`() = runBlocking {
        val ebookRowId = insertEbook("Linked Book")
        database.getAudiobookshelfDao().upsertItemLink(
            AbsItemLinkEntity(
                profileId = "profile-1",
                itemId = "item-1",
                audioBookId = 42,
                ebookRowId = ebookRowId,
            )
        )

        assertEquals(ebookRowId, database.getAudiobookshelfDao().ebookForAudiobook(42)?.id)
    }

    @Test
    fun `audiobooks without an associated ebook return null`() = runBlocking {
        insertEbook("Unlinked Book")
        database.getAudiobookshelfDao().upsertItemLink(
            AbsItemLinkEntity(
                profileId = "profile-1",
                itemId = "item-2",
                audioBookId = 7,
                ebookRowId = null,
            )
        )

        assertNull(database.getAudiobookshelfDao().ebookForAudiobook(7))
        assertNull(database.getAudiobookshelfDao().ebookForAudiobook(999))
    }

    @Test
    fun `excluded ebooks are not auto-linked`() = runBlocking {
        val ebookRowId = insertEbook("Hidden Book", excluded = true)
        database.getAudiobookshelfDao().upsertItemLink(
            AbsItemLinkEntity(
                profileId = "profile-1",
                itemId = "item-3",
                audioBookId = 13,
                ebookRowId = ebookRowId,
            )
        )

        assertNull(database.getAudiobookshelfDao().ebookForAudiobook(13))
    }
}
