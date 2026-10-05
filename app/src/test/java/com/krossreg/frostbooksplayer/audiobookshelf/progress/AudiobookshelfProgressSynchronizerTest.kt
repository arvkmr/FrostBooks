package com.krossreg.frostbooksplayer.audiobookshelf.progress

import android.net.Uri
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsDeviceInfoDto
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsLocalSessionDto
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsServerConfig
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsConnectionRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsOpenIdRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsPlaybackSessionEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsPendingMutationEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsProfileEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfActiveSessionRegistry
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.BookmarkDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudiobookshelfProgressSynchronizerTest {
    private val audiobookDao = mockk<AudiobookDao>(relaxed = true)
    private val bookmarkDao = mockk<BookmarkDao>(relaxed = true)
    private val dao = mockk<AudiobookshelfDao>(relaxed = true)
    private val api = mockk<AudiobookshelfApi>(relaxed = true)
    private val activeSessions = AudiobookshelfActiveSessionRegistry()
    private val synchronizer = AudiobookshelfProgressSynchronizer(
        audiobookDao,
        bookmarkDao,
        dao,
        FakeConnection(),
        api,
        Gson(),
        activeSessions,
    )

    @Test
    fun recoverySkipsLiveSessionAndClosesAbandonedSession() = runTest {
        val live = session("live")
        val abandoned = session("abandoned")
        activeSessions.activate(live.sessionId)
        coEvery { dao.unfinishedSessions("profile") } returns listOf(live, abandoned)

        synchronizer.recoverUnfinishedSessions("profile")

        coVerify(exactly = 0) { api.syncSession(any(), live.sessionId, any()) }
        coVerify(exactly = 0) { api.closeSession(any(), live.sessionId) }
        coVerify(exactly = 1) { api.syncSession(any(), abandoned.sessionId, any()) }
        coVerify(exactly = 1) { api.closeSession(any(), abandoned.sessionId) }
        coVerify(exactly = 0) { dao.deleteSession(live.sessionId) }
        coVerify(exactly = 1) { dao.deleteSession(abandoned.sessionId) }
    }

    @Test
    fun pendingDownloadedCheckpointRetriesThroughLocalSessionEndpoint() = runTest {
        val mutation = localSessionMutation()
        coEvery { dao.pendingMutations(any(), any()) } returns listOf(mutation)

        assertTrue(synchronizer.drainPending())

        coVerify(exactly = 1) { dao.deleteSupersededPlaybackProgress() }
        coVerify(exactly = 1) {
            api.syncLocalSession(any(), match {
                it.id == "local-session" &&
                    it.libraryItemId == "item" &&
                    it.currentTime == 150.0 &&
                    it.timeListening == 30L
            })
        }
        coVerify(exactly = 1) { dao.deleteMutation(mutation.id) }
    }

    @Test
    fun failedDownloadedCheckpointRemainsQueuedAndRequestsWorkerRetry() = runTest {
        val mutation = localSessionMutation()
        coEvery { dao.pendingMutations(any(), any()) } returns listOf(mutation)
        coEvery { api.syncLocalSession(any(), any()) } throws IOException("offline")

        assertFalse(synchronizer.drainPending())

        coVerify(exactly = 0) { dao.deleteMutation(mutation.id) }
        coVerify(exactly = 1) {
            dao.updateMutation(match {
                it.id == mutation.id && it.attemptCount == 1 && it.nextAttemptAt > 0L
            })
        }
    }

    private fun localSessionMutation() = AbsPendingMutationEntity(
        id = 7L,
        profileId = "profile",
        itemId = "item",
        mutationType = "LOCAL_SESSION_SYNC",
        payloadJson = Gson().toJson(
            AbsLocalSessionDto(
                id = "local-session",
                libraryItemId = "item",
                displayTitle = "Book",
                displayAuthor = "Author",
                duration = 3_600.0,
                deviceInfo = AbsDeviceInfoDto(
                    clientVersion = "1",
                    deviceId = "device",
                    deviceName = "Phone",
                    manufacturer = "Maker",
                    model = "Model",
                    sdkVersion = 36,
                ),
                timeListening = 30L,
                startTime = 120.0,
                currentTime = 150.0,
                startedAt = 1_000L,
                updatedAt = 31_000L,
            ),
        ),
    )

    private fun session(id: String) = AbsPlaybackSessionEntity(
        sessionId = id,
        profileId = "profile",
        itemId = "item-$id",
        currentTimeSeconds = 120.0,
        timeListenedSeconds = 30,
        durationSeconds = 3_600.0,
        playMethod = "REMOTE",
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
