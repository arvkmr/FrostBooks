package com.krossreg.frostbooksplayer.audiobookshelf.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.krossreg.frostbooksplayer.core.BookIdentifiers
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.readingSyncIdentifiers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudiobookshelfReadingSyncIdentifiersTest {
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

    private fun insertProfile(id: String, active: Boolean) = runBlocking {
        database.getAudiobookshelfDao().upsertProfile(
            AbsProfileEntity(
                id = id,
                baseUrl = "https://$id.example.test",
                displayName = id,
                serverVersion = "2.36.0",
                authMode = "PASSWORD",
                active = active,
            )
        )
    }

    private fun insertItem(
        profileId: String,
        itemId: String,
        audioBookId: Long? = null,
        ebookRowId: Int? = null,
        isbn: String? = null,
        asin: String? = null,
    ) = runBlocking {
        database.getAudiobookshelfDao().upsertItem(
            AbsItemEntity(
                profileId = profileId,
                itemId = itemId,
                libraryId = "library",
                title = itemId,
                isbn = isbn,
                asin = asin,
                audioBookId = audioBookId,
                ebookRowId = ebookRowId,
                lastSeenSyncId = "sync",
            )
        )
    }

    @Test
    fun `active profile identifiers resolve for audio and ebook rows`() = runBlocking {
        insertProfile("active", active = true)
        insertItem("active", "audio-item", audioBookId = 42, isbn = "9781774248188", asin = "B0BJ353T7J")
        insertItem("active", "ebook-item", ebookRowId = 7, asin = "B0BJ353T7J")

        assertEquals(
            BookIdentifiers(isbn = "9781774248188", asin = "B0BJ353T7J"),
            database.getAudiobookshelfDao().readingSyncIdentifiers("audio", 42),
        )
        assertEquals(
            BookIdentifiers(asin = "B0BJ353T7J"),
            database.getAudiobookshelfDao().readingSyncIdentifiers("ebook", 7),
        )
    }

    @Test
    fun `items without usable identifiers return null`() = runBlocking {
        insertProfile("active", active = true)
        insertItem("active", "blank-item", audioBookId = 9, isbn = " ", asin = "")

        assertNull(database.getAudiobookshelfDao().readingSyncIdentifiers("audio", 9))
    }

    @Test
    fun `only the active profile is consulted`() = runBlocking {
        insertProfile("inactive", active = false)
        insertItem("inactive", "audio-item", audioBookId = 5, isbn = "9781774248188")

        assertNull(database.getAudiobookshelfDao().readingSyncIdentifiers("audio", 5))
    }

    @Test
    fun `catalog items keep signed stable hash ids`() = runBlocking {
        insertProfile("active", active = true)
        val hashedId = -2781205104730711055L
        insertItem("active", "hashed-item", audioBookId = hashedId, isbn = "9781774248188")

        assertEquals(
            BookIdentifiers(isbn = "9781774248188"),
            database.getAudiobookshelfDao().readingSyncIdentifiers("audio", hashedId),
        )
    }

    @Test
    fun `purely local books and unknown types return null`() = runBlocking {
        insertProfile("active", active = true)

        assertNull(database.getAudiobookshelfDao().readingSyncIdentifiers("audio", 1234))
        assertNull(database.getAudiobookshelfDao().readingSyncIdentifiers("unknown", 1))
        assertNull(database.getAudiobookshelfDao().readingSyncIdentifiers("audio", 0))
    }
}
