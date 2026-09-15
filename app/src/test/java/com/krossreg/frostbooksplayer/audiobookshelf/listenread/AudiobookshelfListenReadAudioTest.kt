package com.krossreg.frostbooksplayer.audiobookshelf.listenread

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsServerConfig
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.api.OkHttpAudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsConnectionRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsOpenIdRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsAudioTrackEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsChapterEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsProfileEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudiobookshelfListenReadAudioTest {
    private lateinit var dao: AudiobookshelfDao
    private lateinit var api: AudiobookshelfApi
    private lateinit var resolver: AudiobookshelfListenReadAudio
    private val connection = FakeConnection()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Robolectric's default active network reports as metered; remote-track tests
        // opt in the way a user would (the dedicated metered test manages this itself).
        context.getSharedPreferences("abs_preferences", Context.MODE_PRIVATE)
            .edit().putString("metered_streaming", "ALWAYS").commit()
        dao = mockk()
        val urlBuilder = OkHttpAudiobookshelfApi(OkHttpClient(), Gson())
        api = mockk()
        every { api.url(any(), any()) } answers {
            urlBuilder.url(firstArg(), secondArg())
        }
        coEvery { api.progress(any(), any()) } returns null
        coEvery { dao.chapters("profile", "item") } returns listOf(
            chapter(index = 0, start = 0.0, end = 1200.0),
            chapter(index = 1, start = 1200.0, end = 2400.0),
        )
        resolver = AudiobookshelfListenReadAudio(context, dao, connection, api)
    }

    @Test
    fun nonAudiobookshelfPathsAreIgnored() = runTest {
        assertNull(resolver.resolve("content://books/track.mp3", 1_000L))
        assertNull(resolver.resolve("/storage/emulated/0/book.m4b", 1_000L))
        assertNull(resolver.resolve("abs://profile/item", 1_000L))
        assertNull(resolver.resolve("abs://profile/item/chapter/", 1_000L))
    }

    @Test
    fun downloadedTrackDecodesFromItsSafDocumentWithoutHeaders() = runTest {
        coEvery { dao.tracks("profile", "item") } returns listOf(
            track(ino = "ino-0", startOffsetSeconds = 0.0, durationSeconds = 2400.0, local = "content://downloads/track0.m4b"),
        )

        val source = resolver.resolve("abs://profile/item/chapter/1", 30_000L)!!

        assertEquals("content://downloads/track0.m4b", source.uri.toString())
        assertTrue(source.headers.isEmpty())
        assertEquals(1_230_000L, source.startMs)
        coVerify(exactly = 0) { api.progress(any(), any()) }
    }

    @Test
    fun remoteOnlyTrackBuildsAnAuthenticatedFileDownloadUrl() = runTest {
        coEvery { dao.tracks("profile", "item") } returns listOf(
            track(ino = "ino-0", startOffsetSeconds = 0.0, durationSeconds = 2400.0, local = null),
        )

        val source = resolver.resolve("abs://profile/item/chapter/1", 30_000L)!!

        assertEquals(
            "https://books.example.test/proxy/api/items/item/file/ino-0/download",
            source.uri.toString(),
        )
        assertEquals("Bearer token", source.headers["Authorization"])
        assertEquals("1", source.headers["X-Custom"])
        // Reserved headers never reach the extractor request.
        assertNull(source.headers["Host"])
        assertEquals(1_230_000L, source.startMs)
        // One cheap authenticated call keeps the token handed to MediaExtractor fresh.
        coVerify(exactly = 1) { api.progress(connection.config, "item") }
    }

    @Test
    fun chapterSpanningTwoTracksResolvesTheContainingTrack() = runTest {
        coEvery { dao.tracks("profile", "item") } returns listOf(
            track(ino = "ino-0", startOffsetSeconds = 0.0, durationSeconds = 1200.0, local = null),
            track(ino = "ino-1", trackIndex = 1, startOffsetSeconds = 1200.0, durationSeconds = 1200.0, local = null),
        )

        val source = resolver.resolve("abs://profile/item/chapter/0", 1_500_000L)!!

        assertTrue(source.uri.toString().endsWith("/api/items/item/file/ino-1/download"))
        assertEquals(300_000L, source.startMs)
    }

    @Test
    fun declaredChapterMidFileRebasesThePositionIntoTheTrack() = runTest {
        coEvery { dao.chapters("profile", "item") } returns listOf(
            chapter(index = 0, start = 1800.0, end = 2400.0),
        )
        coEvery { dao.tracks("profile", "item") } returns listOf(
            track(ino = "ino-0", startOffsetSeconds = 0.0, durationSeconds = 2400.0, local = "content://downloads/book.m4b"),
        )

        val source = resolver.resolve("abs://profile/item/chapter/0", 10_000L)!!

        assertEquals("content://downloads/book.m4b", source.uri.toString())
        assertEquals(1_810_000L, source.startMs)
    }

    @Test
    fun itemWithoutTracksOrChaptersYieldsNoSource() = runTest {
        coEvery { dao.tracks("profile", "item") } returns emptyList()
        assertNull(resolver.resolve("abs://profile/item/chapter/0", 0L))

        coEvery { dao.tracks("profile", "item") } returns listOf(
            track(ino = "ino-0", startOffsetSeconds = 0.0, durationSeconds = 2400.0, local = null),
        )
        coEvery { dao.chapters("profile", "item") } returns emptyList()
        assertNull(resolver.resolve("abs://profile/item/chapter/0", 0L))
    }

    @Test
    fun meteredNetworkRefusesRemoteStreamingUnlessAlwaysAllowed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("abs_preferences", Context.MODE_PRIVATE)

        preferences.edit().putString("metered_streaming", "ASK").commit()
        assertTrue(
            runCatching { resolver.assertStreamingAllowed(metered = true) }.exceptionOrNull() is IOException,
        )

        preferences.edit().putString("metered_streaming", "NEVER").commit()
        assertTrue(
            runCatching { resolver.assertStreamingAllowed(metered = true) }.exceptionOrNull() is IOException,
        )

        preferences.edit().putString("metered_streaming", "ALWAYS").commit()
        resolver.assertStreamingAllowed(metered = true)

        preferences.edit().remove("metered_streaming").commit()
        resolver.assertStreamingAllowed(metered = false)
    }

    private fun chapter(index: Int, start: Double, end: Double) = AbsChapterEntity(
        profileId = "profile",
        itemId = "item",
        chapterIndex = index,
        audioBookId = 1L,
        title = "Chapter ${index + 1}",
        startSeconds = start,
        endSeconds = end,
        logicalLocator = "abs://profile/item/chapter/$index",
    )

    private fun track(
        ino: String,
        startOffsetSeconds: Double,
        durationSeconds: Double,
        local: String?,
        trackIndex: Int = 0,
    ) = AbsAudioTrackEntity(
        profileId = "profile",
        itemId = "item",
        trackIndex = trackIndex,
        ino = ino,
        filename = "track-$trackIndex.m4b",
        mimeType = "audio/mp4",
        startOffsetSeconds = startOffsetSeconds,
        durationSeconds = durationSeconds,
        size = 1_000L,
        localDocumentUri = local,
    )

    private class FakeConnection : AudiobookshelfConnectionRepository {
        val config = AbsServerConfig(
            profileId = "profile",
            baseUrl = "https://books.example.test/proxy",
            accessToken = "token",
            customHeaders = mapOf("X-Custom" to "1", "Host" to "not-a-real-header"),
        )

        override suspend fun <T> authorized(block: suspend (AbsServerConfig) -> T): T = block(config)
        override suspend fun authorizedConfig(): AbsServerConfig = config
        override suspend fun activeProfile(): AbsProfileEntity? = null
        override suspend fun connectWithPassword(request: AbsConnectionRequest): AbsProfileEntity = error("unused")
        override suspend fun beginOpenId(baseUrl: String, customHeaders: Map<String, String>): AbsOpenIdRequest = error("unused")
        override suspend fun completeOpenId(request: AbsOpenIdRequest, callback: android.net.Uri): AbsProfileEntity = error("unused")
        override suspend fun completePendingOpenId(callback: android.net.Uri): AbsProfileEntity = error("unused")
        override suspend fun disconnect() = Unit
    }
}
