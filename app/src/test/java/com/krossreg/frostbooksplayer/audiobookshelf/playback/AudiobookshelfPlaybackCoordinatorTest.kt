package com.krossreg.frostbooksplayer.audiobookshelf.playback

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsLocalSessionDto
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsProgressDto
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsServerConfig
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsConnectionRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsOpenIdRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsAudioTrackEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsChapterEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsProfileEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsProgressEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.db.AudioFileDao
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.LinkedList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AudiobookshelfPlaybackCoordinatorTest {
    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun downloadedBookFetchesServerProgressBeforeItIsRestored() = runTest(mainDispatcher) {
        val context = mockk<Context>()
        val resolver = mockk<ContentResolver>()
        val descriptor = mockk<ParcelFileDescriptor>(relaxed = true)
        every { context.contentResolver } returns resolver
        every { resolver.openFileDescriptor(any(), "r") } returns descriptor

        val player = mockk<AudioBookPlayer>(relaxed = true)
        val catalog = mockk<AudiobookshelfCatalogRepository>(relaxed = true)
        val api = mockk<AudiobookshelfApi>(relaxed = true)
        val dao = mockk<AudiobookshelfDao>(relaxed = true)
        val audioFileDao = mockk<AudioFileDao>(relaxed = true)
        val audiobookDao = mockk<AudiobookDao>(relaxed = true)
        val chapters = listOf(
            chapter(index = 0, start = 0.0, end = 100.0),
            chapter(index = 1, start = 100.0, end = 200.0),
        )
        coEvery { dao.progress("profile", "item") } returns AbsProgressEntity(
            profileId = "profile",
            itemId = "item",
            currentTimeSeconds = 20.0,
            durationSeconds = 200.0,
        )
        coEvery { api.progress(any(), "item") } returns AbsProgressDto(
            currentTime = 125.0,
            duration = 200.0,
            lastUpdate = 10_000L,
        )
        coEvery { dao.tracks("profile", "item") } returns listOf(
            AbsAudioTrackEntity(
                profileId = "profile",
                itemId = "item",
                trackIndex = 0,
                ino = "track",
                filename = "book.mp3",
                mimeType = "audio/mpeg",
                startOffsetSeconds = 0.0,
                durationSeconds = 200.0,
                size = 1L,
                localDocumentUri = "content://downloads/book.mp3",
            ),
        )
        coEvery { dao.chapters("profile", "item") } returns chapters
        every { player.restoreRemoteBook(any(), any()) } returns true

        val coordinator = DefaultAudiobookshelfPlaybackCoordinator(
            context,
            player,
            catalog,
            FakeConnection(),
            api,
            dao,
            audioFileDao,
            audiobookDao,
            Gson(),
            AudiobookshelfActiveSessionRegistry(),
        )
        val restoredBook = slot<AudioBook>()

        assertTrue(coordinator.restore(book()))

        coVerifyOrder {
            api.progress(any(), "item")
            dao.tracks("profile", "item")
            player.restoreRemoteBook(capture(restoredBook), any())
        }
        assertEquals(1, restoredBook.captured.currentIndex)
        assertEquals(25f, restoredBook.captured.audioFileList[1].elapsedSeconds)

        // Another device advances while this restored book is paused. Resuming must
        // read that checkpoint without first uploading the old active session.
        coEvery { api.progress(any(), "item") } returns AbsProgressDto(
            currentTime = 175.0,
            duration = 200.0,
        )
        every { player.play(any(), any()) } returns true
        assertTrue(coordinator.play(book()))
        verify { player.play(capture(restoredBook), any()) }
        assertEquals(75f, restoredBook.captured.audioFileList[1].elapsedSeconds)
        coVerify(exactly = 0) { api.updateProgress(any(), any(), any()) }

    }

    @Test
    fun downloadedProgressUsesLocalSessionSyncInsteadOfAProgressPatch() = runTest(mainDispatcher) {
        val context = mockk<Context>(relaxed = true)
        val resolver = mockk<ContentResolver>()
        every { context.contentResolver } returns resolver
        every { resolver.openFileDescriptor(any(), "r") } returns mockk(relaxed = true)
        val player = mockk<AudioBookPlayer>(relaxed = true)
        val api = mockk<AudiobookshelfApi>(relaxed = true)
        val dao = mockk<AudiobookshelfDao>(relaxed = true)
        coEvery { api.progress(any(), "item") } returns null
        coEvery { dao.progress("profile", "item") } returns AbsProgressEntity(
            profileId = "profile",
            itemId = "item",
            currentTimeSeconds = 20.0,
            durationSeconds = 200.0,
        )
        coEvery { dao.tracks("profile", "item") } returns listOf(
            AbsAudioTrackEntity(
                profileId = "profile",
                itemId = "item",
                trackIndex = 0,
                ino = "track",
                filename = "book.mp3",
                mimeType = "audio/mpeg",
                startOffsetSeconds = 0.0,
                durationSeconds = 200.0,
                size = 1L,
                localDocumentUri = "content://downloads/book.mp3",
            ),
        )
        coEvery { dao.chapters("profile", "item") } returns listOf(
            chapter(index = 0, start = 0.0, end = 100.0),
            chapter(index = 1, start = 100.0, end = 200.0),
        )
        every { player.restoreRemoteBook(any(), any()) } returns true
        every { player.isPlaying() } returns true
        val coordinator = DefaultAudiobookshelfPlaybackCoordinator(
            context,
            player,
            mockk(relaxed = true),
            FakeConnection(),
            api,
            dao,
            mockk(relaxed = true),
            mockk(relaxed = true),
            Gson(),
            AudiobookshelfActiveSessionRegistry(),
        )
        val restoredBook = slot<AudioBook>()
        assertTrue(coordinator.restore(book()))
        verify { player.restoreRemoteBook(capture(restoredBook), any()) }
        val chapter = restoredBook.captured.audioFileList.first()

        coordinator.onProgressUpdate(
            chapter,
            restoredBook.captured,
            elapsedTime = 21f,
            duration = 100f,
            totalElapsedTime = 21f,
            totalDuration = 200f,
        )
        coordinator.syncNow()

        val payload = slot<AbsLocalSessionDto>()
        coVerify(exactly = 1) { api.syncLocalSession(any(), capture(payload)) }
        coVerify(exactly = 0) { api.updateProgress(any(), any(), any()) }
        coVerify(exactly = 1) { dao.deletePendingPlaybackProgress("profile", "item") }
        assertEquals("item", payload.captured.libraryItemId)
        assertEquals("Book", payload.captured.displayTitle)
        assertEquals(3, payload.captured.playMethod)
        assertEquals(20.0, payload.captured.startTime, 0.0)
        assertEquals(21.0, payload.captured.currentTime, 0.0)
    }

    @Test
    fun foregroundRefreshAppliesNewServerPositionWithoutStartingPlayback() = runTest(mainDispatcher) {
        val context = mockk<Context>(relaxed = true)
        val player = mockk<AudioBookPlayer>(relaxed = true)
        val api = mockk<AudiobookshelfApi>(relaxed = true)
        val dao = mockk<AudiobookshelfDao>(relaxed = true)
        val audiobookDao = mockk<AudiobookDao>(relaxed = true)
        every { player.activeBook } returns book()
        every { player.applyExternalProgress(125f) } returns true
        coEvery { dao.progress("profile", "item") } returns AbsProgressEntity(
            profileId = "profile",
            itemId = "item",
            currentTimeSeconds = 20.0,
            durationSeconds = 200.0,
        )
        coEvery { api.progress(any(), "item") } returns AbsProgressDto(
            currentTime = 125.0,
            duration = 200.0,
            lastUpdate = 10_000L,
        )
        coEvery { dao.chapters("profile", "item") } returns listOf(
            chapter(index = 0, start = 0.0, end = 100.0),
            chapter(index = 1, start = 100.0, end = 200.0),
        )

        val coordinator = DefaultAudiobookshelfPlaybackCoordinator(
            context,
            player,
            mockk(relaxed = true),
            FakeConnection(),
            api,
            dao,
            mockk(relaxed = true),
            audiobookDao,
            Gson(),
            AudiobookshelfActiveSessionRegistry(),
        )

        assertTrue(coordinator.refreshActiveProgress())

        coVerify(exactly = 1) { api.progress(any(), "item") }
        verify(exactly = 1) { player.applyExternalProgress(125f) }
        verify(exactly = 0) { player.play() }
    }

    @Test
    fun streamTimeoutIsReportedAsFalseAndNoticeInsteadOfAThrownException() = runTest(mainDispatcher) {
        // Regression for a process kill: callers run play()/restore() on Main.immediate
        // coroutines; an uncaught SocketTimeoutException escaping the streaming tail
        // crashed the app when the coroutine was already cancelling.
        // Real application context so Settings.Secure (deviceInfo's ANDROID_ID lookup)
        // resolves through Robolectric's shadows instead of a relaxed mock that throws.
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("abs_preferences", Context.MODE_PRIVATE)
            .edit().putString("metered_streaming", "ALWAYS").commit()
        val player = mockk<AudioBookPlayer>(relaxed = true)
        val catalog = mockk<AudiobookshelfCatalogRepository>(relaxed = true)
        val api = mockk<AudiobookshelfApi>(relaxed = true)
        val dao = mockk<AudiobookshelfDao>(relaxed = true)
        coEvery { dao.tracks("profile", "item") } returns emptyList()
        coEvery { api.startPlayback(any(), any(), any()) } throws java.net.SocketTimeoutException("connect timed out")

        val coordinator = DefaultAudiobookshelfPlaybackCoordinator(
            context,
            player,
            catalog,
            FakeConnection(),
            api,
            dao,
            mockk(relaxed = true),
            mockk(relaxed = true),
            Gson(),
            AudiobookshelfActiveSessionRegistry(),
        )
        val notices = mutableListOf<String>()
        val noticesJob = launch(start = CoroutineStart.UNDISPATCHED) { coordinator.notices.collect { notices += it } }

        val started = runCatching { coordinator.play(book()) }

        assertTrue(started.isSuccess)
        assertFalse(started.getOrThrow())
        verify(exactly = 0) { player.play(any(), any()) }
        runCurrent()
        coVerify { api.startPlayback(any(), any(), any()) }
        assertTrue(notices.any { it.contains("reach", ignoreCase = true) })
        noticesJob.cancel()
    }

    @Test
    fun streamUsesCredentialsFromSuccessfulAuthorizedRequest() = runTest(mainDispatcher) {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("abs_preferences", Context.MODE_PRIVATE)
            .edit().putString("metered_streaming", "ALWAYS").commit()
        val player = mockk<AudioBookPlayer>(relaxed = true)
        every { player.play(any(), any()) } returns true
        val api = mockk<AudiobookshelfApi>(relaxed = true)
        val session = Gson().fromJson(
            """{"id":"session","duration":200,"playMethod":1,"audioTracks":[{"index":0,"duration":200,"startOffset":0,"contentUrl":"hls/session.m3u8"}]}""",
            com.krossreg.frostbooksplayer.audiobookshelf.api.AbsPlaybackSessionDto::class.java,
        )
        coEvery { api.startPlayback(any(), any(), any()) } returns session
        val connection = object : AudiobookshelfConnectionRepository by FakeConnection() {
            override suspend fun authorizedConfig() = AbsServerConfig("profile", "https://books.example.test", "expired")
            override suspend fun <T> authorized(block: suspend (AbsServerConfig) -> T): T =
                block(AbsServerConfig("profile", "https://books.example.test", "renewed"))
        }
        val coordinator = DefaultAudiobookshelfPlaybackCoordinator(
            context, player, mockk(relaxed = true), connection, api,
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            Gson(), AudiobookshelfActiveSessionRegistry(),
        )

        assertTrue(coordinator.play(book()))
        verify { player.play(any(), match {
            it.assets.single().requestHeaders["Authorization"] == "Bearer renewed"
        }) }
    }

    private fun book() = AudioBook(
        audioBookId = 42L,
        name = "Book",
        remoteProfileId = "profile",
        remoteItemId = "item",
        audioFileList = LinkedList(
            listOf(
                audioFile(index = 0),
                audioFile(index = 1),
            ),
        ),
    )

    private fun audioFile(index: Int) = AudioFile(
        id = index.toLong(),
        index = index,
        path = "abs://profile/item/chapter/$index",
        name = "Chapter ${index + 1}",
        durationinSecs = 100f,
        elapsedSeconds = if (index == 0) 20f else 0f,
        audioBookId = 42L,
        size = 0L,
    )

    private fun chapter(index: Int, start: Double, end: Double) = AbsChapterEntity(
        profileId = "profile",
        itemId = "item",
        chapterIndex = index,
        audioBookId = 42L,
        title = "Chapter ${index + 1}",
        startSeconds = start,
        endSeconds = end,
        logicalLocator = "abs://profile/item/chapter/$index",
    )

    private class FakeConnection : AudiobookshelfConnectionRepository {
        private val config = AbsServerConfig("profile", "https://books.example.test")

        override suspend fun <T> authorized(block: suspend (AbsServerConfig) -> T): T = block(config)
        override suspend fun authorizedConfig(): AbsServerConfig = config
        override suspend fun activeProfile(): AbsProfileEntity? = null
        override suspend fun connectWithPassword(request: AbsConnectionRequest): AbsProfileEntity = error("unused")
        override suspend fun beginOpenId(baseUrl: String, customHeaders: Map<String, String>): AbsOpenIdRequest = error("unused")
        override suspend fun completeOpenId(request: AbsOpenIdRequest, callback: Uri): AbsProfileEntity = error("unused")
        override suspend fun completePendingOpenId(callback: Uri): AbsProfileEntity = error("unused")
        override suspend fun disconnect() = Unit
    }
}
