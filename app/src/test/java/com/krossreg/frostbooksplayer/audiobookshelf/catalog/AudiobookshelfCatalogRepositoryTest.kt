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
import com.krossreg.frostbooksplayer.core.BookIdentifiers
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import com.krossreg.frostbooksplayer.core.readingSyncIdentifiers
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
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
@OptIn(ExperimentalCoroutinesApi::class)
class AudiobookshelfCatalogRepositoryTest {
    private lateinit var database: AudioDatabase
    private lateinit var api: AudiobookshelfApi
    private lateinit var coverCache: AudiobookshelfCoverCache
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
        coverCache = mockk()
        coEvery { coverCache.cover(any(), any()) } returns null
        repository = DefaultAudiobookshelfCatalogRepository(
            context.applicationContext,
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
    fun repeatedSyncReusesGroupAndRepairsDuplicateMirrorRows() = runTest {
        val collections = database.getCollectionDao()
        val path = "audiobookshelf-group://profile/library/series/series"
        val retained = collections.insert(com.krossreg.frostbooksplayer.core.db.CollectionEntity(
            id = 100, name = "Saga", path = path,
        ))
        collections.insert(com.krossreg.frostbooksplayer.core.db.CollectionEntity(
            id = 101, name = "Saga", path = path,
        ))
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(combinedItem()), total = 1,
        )
        coEvery { api.expandedItem(any(), "item", true) } returns combinedItem()
        coEvery { api.librarySeries(any(), "library") } returns AbsGroupingPageDto(
            listOf(AbsGroupingDto("series", name = "Saga", books = listOf(combinedItem()))),
        )

        repeat(2) { assertTrue(repository.sync().complete) }

        assertEquals(retained, collections.getAllCollectionsSync().single().id)
        assertEquals(retained, database.getAudioBookDao().getAudioBookByRemoteItem(profile.id, "item")?.book?.collectionId)
        assertEquals(retained, database.getEbookDao().getEbookByRemoteItem(profile.id, "item")?.collectionId)
    }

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
    fun itemIdentifiersArePersistedForReadingSync() = runTest {
        // A connected profile row exists before any catalog sync; reading-sync
        // identifier lookups join against it.
        database.getAudiobookshelfDao().upsertProfile(profile)
        val identified = combinedItem().copy(
            media = combinedItem().media?.copy(
                metadata = combinedItem().media?.metadata?.copy(
                    isbn = " 978-1774248188 ",
                    asin = "B0BJ353T7J",
                ),
            ),
        )
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(identified), total = 1,
        )
        coEvery { api.expandedItem(any(), "item", true) } returns identified

        repository.sync()

        val item = database.getAudiobookshelfDao().item(profile.id, "item")
        assertEquals("978-1774248188", item?.isbn)
        assertEquals("B0BJ353T7J", item?.asin)
        val audioBookId = item?.audioBookId ?: 0L
        val ebookRowId = (item?.ebookRowId ?: 0).toLong()
        assertEquals(
            BookIdentifiers(isbn = "978-1774248188", asin = "B0BJ353T7J"),
            database.getAudiobookshelfDao().readingSyncIdentifiers("audio", audioBookId),
        )
        assertEquals(
            BookIdentifiers(isbn = "978-1774248188", asin = "B0BJ353T7J"),
            database.getAudiobookshelfDao().readingSyncIdentifiers("ebook", ebookRowId),
        )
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
        coEvery { coverCache.cover(profile.id, item.id) } returns "/covers/item.jpg"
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
        val groupingCovers = dao.observeGroupingAudiobookCovers().first()
        assertEquals(
            setOf("SERIES" to "series", "COLLECTION" to "collection"),
            groupingCovers.map { it.groupingType to it.groupingId }.toSet(),
        )
        assertTrue(groupingCovers.all { it.coverPath == "/covers/item.jpg" })
    }

    @Test
    fun groupingsAppearFirstAndFillWhileLaterItemsAreStillExpanding() = runTest {
        val first = combinedItem().copy(id = "first")
        val second = combinedItem().copy(id = "second")
        val firstExpansionStarted = CompletableDeferred<Unit>()
        val releaseFirstExpansion = CompletableDeferred<Unit>()
        val secondExpansionStarted = CompletableDeferred<Unit>()
        val releaseSecondExpansion = CompletableDeferred<Unit>()
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(first, second),
            total = 2,
        )
        coEvery { api.librarySeries(any(), "library") } returns AbsGroupingPageDto(
            listOf(AbsGroupingDto("series", name = "Series", books = listOf(first, second))),
        )
        coEvery { api.libraryCollections(any(), "library") } returns AbsGroupingPageDto(
            listOf(AbsGroupingDto("collection", name = "Collection", books = listOf(first, second))),
        )
        coEvery { api.expandedItem(any(), "first", true) } coAnswers {
            firstExpansionStarted.complete(Unit)
            releaseFirstExpansion.await()
            first
        }
        coEvery { api.expandedItem(any(), "second", true) } coAnswers {
            secondExpansionStarted.complete(Unit)
            releaseSecondExpansion.await()
            second
        }

        val sync = backgroundScope.async { repository.sync() }
        firstExpansionStarted.await()

        assertEquals(
            setOf("Series", "Collection"),
            database.getCollectionDao().getRootCollectionsSync().map { it.name }.toSet(),
        )

        releaseFirstExpansion.complete(Unit)
        secondExpansionStarted.await()
        assertEquals(
            1,
            database.getAudiobookshelfDao().groupingAudiobooks(profile.id, "SERIES", "series").size,
        )

        releaseSecondExpansion.complete(Unit)
        assertTrue(sync.await().complete)
        assertEquals(2, database.getAudiobookshelfDao().groupingAudiobooks(profile.id, "SERIES", "series").size)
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

    @Test
    fun concurrentSyncRequestsAreSerializedBeforeReconciliation() = runTest {
        val item = combinedItem()
        val firstExpansionStarted = CompletableDeferred<Unit>()
        val releaseFirstExpansion = CompletableDeferred<Unit>()
        var expansionCount = 0
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(item), total = 1,
        )
        coEvery { api.expandedItem(any(), "item", true) } coAnswers {
            expansionCount += 1
            if (expansionCount == 1) {
                firstExpansionStarted.complete(Unit)
                releaseFirstExpansion.await()
            }
            item
        }

        val first = backgroundScope.async { repository.sync() }
        firstExpansionStarted.await()
        val second = backgroundScope.async { repository.sync() }
        runCurrent()

        // The second request must wait; two live sync IDs can delete each other's rows.
        coVerify(exactly = 1) { api.libraries(any()) }

        releaseFirstExpansion.complete(Unit)
        assertTrue(first.await().complete)
        assertTrue(second.await().complete)
        assertNotNull(database.getAudiobookshelfDao().item(profile.id, "item"))
        assertEquals(1, database.getAudioBookDao().getLibraryBooksSync().size)
    }

    @Test
    fun syncReattachesSafAudioFromDownloadedBookDetachedByInterruptedReconciliation() = runTest {
        val base = combinedItem()
        val item = base.copy(
            media = base.media?.copy(
                tracks = listOf(
                    AbsTrackDto(
                        index = 1,
                        duration = 120.0,
                        mimeType = "audio/mp4",
                        metadata = AbsTrackMetadataDto(filename = "Book.m4b"),
                    ),
                ),
            ),
        )
        coEvery { api.libraryItems(any(), "library", 0, 100) } returns AbsLibraryItemsResponseDto(
            results = listOf(item), total = 1,
        )
        coEvery { api.expandedItem(any(), "item", true) } returns item
        repository.sync()

        val audiobookDao = database.getAudioBookDao()
        val absDao = database.getAudiobookshelfDao()
        val detached = requireNotNull(audiobookDao.getAudioBookByRemoteItem(profile.id, "item"))
        detached.book.origin = MediaOrigin.LOCAL
        detached.book.availability = MediaAvailability.ON_DEVICE
        audiobookDao.replaceBookMetadataAndFiles(
            detached.book,
            listOf(
                detached.bookFiles.single().copy(
                    index = 1,
                    path = "content://downloads/Book.m4b",
                ),
            ),
        )
        absDao.deleteTracks(profile.id, "item")

        repository.sync()

        assertEquals(
            "content://downloads/Book.m4b",
            absDao.tracks(profile.id, "item").single().localDocumentUri,
        )
        assertEquals(
            MediaOrigin.AUDIOBOOKSHELF,
            audiobookDao.getAudioBookByRemoteItem(profile.id, "item")?.book?.origin,
        )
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
