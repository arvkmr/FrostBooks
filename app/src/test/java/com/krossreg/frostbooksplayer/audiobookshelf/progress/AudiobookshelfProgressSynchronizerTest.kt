package com.krossreg.frostbooksplayer.audiobookshelf.progress

import android.net.Uri
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsServerConfig
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsConnectionRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsOpenIdRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsPlaybackSessionEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsProfileEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfActiveSessionRegistry
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.BookmarkDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test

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
