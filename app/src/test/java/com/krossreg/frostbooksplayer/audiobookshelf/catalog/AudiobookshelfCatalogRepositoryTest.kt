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
        coEvery { api.expandedItem(any(), "item", true) } returns combinedItem()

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
        coEvery { api.expandedItem(any(), "item", true) } returns combinedItem()
        repository.sync()
        coEvery { api.libraryItems(any(), "library", 0, 100) } throws IOException("network lost")

        val result = repository.sync()

        assertFalse(result.complete)
        assertNotNull(database.getAudiobookshelfDao().item(profile.id, "item"))
        assertNotNull(database.getAudioBookDao().getAudioBookByRemoteItem(profile.id, "item"))
    }

    @Test
    fun expandedTracksBecomeChaptersAndServerSeriesBecomeCollections() = runTest {
        val minified = AbsLibraryItemDto(
            id = "multi-book-item",
            libraryId = "library",
            media = AbsMediaDto(
                metadata = AbsMetadataDto(title = "Saga"),
                duration = 300.0,
                numTracks = 2,
                numAudioFiles = 2,
            ),
        )
        val expanded = minified.copy(
            media = minified.media?.copy(
                tracks = listOf(
                    AbsTrackDto(index = 0, startOffset = 0.0, duration = 120.0, title = "Book One.m4b"),
                    AbsTrackDto(index = 1, startOffset = 120.0, duration = 180.0, title = "Book Two.m4b"),
                ),
                audioFiles = listOf(
                    AbsAudioFileDto(index = 0, ino = "one", duration = 120.0, metadata = AbsFileMetadataDto(filename = "Book One.m4b")),
                    AbsAudioFileDto(index = 1, ino = "two", duration = 180.0, metadata = AbsFileMetadataDto(filename = "Book Two.m4b")),
                ),
                chapters = emptyList(),
            ),
        )
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(minified), total = 1,
        )
        coEvery { api.expandedItem(any(), "multi-book-item", true) } returns expanded
        coEvery { api.librarySeries(any(), "library") } returns AbsGroupingPageDto(
            listOf(AbsGroupingDto("series", name = "Saga", books = listOf(minified))),
        )

        repository.sync()

        val remote = database.getAudioBookDao().getAudioBookByRemoteItem(profile.id, "multi-book-item")
        val chapters = database.getAudiobookshelfDao().chapters(profile.id, "multi-book-item")
        val collection = database.getCollectionDao().getRootCollectionsSync().single()
        assertEquals(listOf("Book One.m4b", "Book Two.m4b"), remote?.bookFiles?.sortedBy { it.index }?.map { it.name })
        assertEquals(listOf("Book One.m4b", "Book Two.m4b"), chapters.map { it.title })
        assertEquals("Saga", collection.name)
        assertEquals(1, collection.bookCount)
        assertEquals(collection.id, remote?.book?.collectionId)
        assertTrue(collection.path.startsWith("audiobookshelf-group://profile/library/series/"))
    }

    @Test
    fun overlappingServerGroupsRetainAllMembershipsWhenOnePrimaryCollectionWins() = runTest {
        val item = combinedItem()
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(item), total = 1,
        )
        coEvery { api.expandedItem(any(), "item", true) } returns item
        coEvery { api.librarySeries(any(), "library") } returns AbsGroupingPageDto(
            listOf(AbsGroupingDto("series", name = "Series", books = listOf(item))),
        )
        coEvery { api.libraryCollections(any(), "library") } returns AbsGroupingPageDto(
            listOf(AbsGroupingDto("collection", name = "Collection", books = listOf(item))),
        )

        repository.sync()

        val dao = database.getAudiobookshelfDao()
        assertEquals(1, dao.groupingAudiobooks(profile.id, "SERIES", "series").size)
        assertEquals(1, dao.groupingAudiobooks(profile.id, "COLLECTION", "collection").size)
        assertEquals(1, dao.groupingEbooks(profile.id, "SERIES", "series").size)
        assertEquals(1, dao.groupingEbooks(profile.id, "COLLECTION", "collection").size)
    }

    @Test
    fun seriesMetadataKeepsBookOffRootShelfWhenSeriesResponseOmitsBooks() = runTest {
        val base = combinedItem()
        val item = base.copy(
            media = base.media?.copy(
                metadata = base.media.metadata?.copy(
                    series = listOf(AbsSeriesSequenceDto(id = "series", name = "Saga", sequence = "1")),
                ),
            ),
        )
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(item), total = 1,
        )
        coEvery { api.expandedItem(any(), "item", true) } returns item
        coEvery { api.librarySeries(any(), "library") } returns AbsGroupingPageDto(
            listOf(AbsGroupingDto("series", name = "Saga", books = null)),
        )

        repository.sync()

        val remote = database.getAudioBookDao().getAudioBookByRemoteItem(profile.id, "item")
        val collection = database.getCollectionDao().getRootCollectionsSync().single()
        assertEquals(collection.id, remote?.book?.collectionId)
        assertTrue(database.getAudioBookDao().getRootLibraryBooksSync().isEmpty())
        assertEquals(
            1,
            database.getAudiobookshelfDao().groupingAudiobooks(profile.id, "SERIES", "series").size,
        )
    }

    @Test
    fun largeCatalogPagePersistsAcrossBoundedWriteBatches() = runTest {
        val items = (0 until 25).map { index ->
            combinedItem().copy(id = "item-$index")
        }
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = items, total = items.size,
        )
        items.forEach { item ->
            coEvery { api.expandedItem(any(), item.id, true) } returns item
        }

        val result = repository.sync()

        assertTrue(result.complete)
        assertEquals(25, result.itemsUpserted)
        assertEquals(25, database.getAudioBookDao().getRootLibraryBooksSync().size)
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
