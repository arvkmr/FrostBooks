package com.krossreg.frostbooksplayer.audiobookshelf.catalog

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.audiobookshelf.api.*
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsConnectionRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsOpenIdRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsProfileEntity
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import io.mockk.coEvery
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudiobookshelfCatalogRepositoryTest {
    private lateinit var database: AudioDatabase
    private lateinit var api: AudiobookshelfApi
    private lateinit var repository: AudiobookshelfCatalogRepository
    private val profile = AbsProfileEntity(
        id = "profile",
        baseUrl = "https://books.example.test/proxy",
        displayName = "Server",
        serverVersion = "2.26.0",
        authMode = "PASSWORD",
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AudioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        api = mockk()
        val connection = FakeConnection(profile)
        val coverCache = mockk<AudiobookshelfCoverCache>()
        coEvery { coverCache.cover(any(), any()) } returns null
        repository = DefaultAudiobookshelfCatalogRepository(
            database,
            database.getAudiobookshelfDao(),
            api,
            connection,
            coverCache,
            Gson(),
        )
        coEvery { api.libraries(any()) } returns AbsLibrariesResponseDto(
            listOf(AbsLibraryDto("library", "Books", "book")),
        )
        coEvery { api.librarySeries(any(), any()) } returns AbsGroupingPageDto(emptyList())
        coEvery { api.libraryCollections(any(), any()) } returns AbsGroupingPageDto(emptyList())
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun combinedAudioAndEpubItemCreatesTwoLinkedCards() = runTest {
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(combinedItem()),
            total = 1,
            limit = 100,
            page = 0,
        )

        val result = repository.sync()

        val item = database.getAudiobookshelfDao().item(profile.id, "item")
        val audiobook = database.getAudioBookDao().getAudioBookByRemoteItem(profile.id, "item")
        val ebook = database.getEbookDao().getEbookByRemoteItem(profile.id, "item")
        assertTrue(result.complete)
        assertNotNull(audiobook)
        assertNotNull(ebook)
        assertEquals(item?.audioBookId, audiobook?.book?.audioBookId)
        assertEquals(item?.ebookRowId, ebook?.id)
        assertEquals("abs://profile/item/chapter/0", audiobook?.bookFiles?.single()?.path)
    }

    @Test
    fun failedLibraryPageDoesNotDeletePreviouslySynchronizedItem() = runTest {
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(combinedItem()), total = 1,
        )
        repository.sync()
        coEvery { api.libraryItems(any(), "library", 0, 100) } throws IOException("network lost")

        val result = repository.sync()

        assertFalse(result.complete)
        assertNotNull(database.getAudiobookshelfDao().item(profile.id, "item"))
        assertNotNull(database.getAudioBookDao().getAudioBookByRemoteItem(profile.id, "item"))
    }

    private fun combinedItem() = AbsLibraryItemDto(
        id = "item",
        libraryId = "library",
        media = AbsMediaDto(
            metadata = AbsMetadataDto(title = "Both", authorName = "Author"),
            duration = 120.0,
            chapters = listOf(AbsChapterDto(start = 0.0, end = 120.0, title = "Full book")),
            ebookFile = AbsFileDto(
                ino = "epub-ino",
                metadata = AbsFileMetadataDto(filename = "Both.epub", ext = "epub"),
                size = 100L,
                mimeType = "application/epub+zip",
            ),
        ),
    )

    private class FakeConnection(
        private val profile: AbsProfileEntity,
    ) : AudiobookshelfConnectionRepository {
        private val config = AbsServerConfig(profile.id, profile.baseUrl, "token")
        override suspend fun activeProfile(): AbsProfileEntity = profile
        override suspend fun authorizedConfig(): AbsServerConfig = config
        override suspend fun <T> authorized(block: suspend (AbsServerConfig) -> T): T = block(config)
        override suspend fun connectWithPassword(request: AbsConnectionRequest) = error("unused")
        override suspend fun beginOpenId(baseUrl: String, customHeaders: Map<String, String>): AbsOpenIdRequest = error("unused")
        override suspend fun completeOpenId(request: AbsOpenIdRequest, callback: Uri) = error("unused")
        override suspend fun completePendingOpenId(callback: Uri) = error("unused")
        override suspend fun disconnect() = Unit
    }
}
