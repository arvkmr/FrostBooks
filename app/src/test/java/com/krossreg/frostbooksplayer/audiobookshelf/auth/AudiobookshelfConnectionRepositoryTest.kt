package com.krossreg.frostbooksplayer.audiobookshelf.auth

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsAuthResponseDto
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsStatusDto
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsUserDto
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfHttpException
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsProfileEntity
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudiobookshelfConnectionRepositoryTest {
    private lateinit var database: AudioDatabase
    private lateinit var api: AudiobookshelfApi
    private lateinit var credentials: MemoryCredentialStore
    private lateinit var repository: AudiobookshelfConnectionRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AudioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        api = mockk()
        credentials = MemoryCredentialStore()
        repository = DefaultAudiobookshelfConnectionRepository(
            database,
            database.getAudiobookshelfDao(),
            api,
            credentials,
            Gson(),
        )
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun rejectsServersOlderThan226BeforeSendingCredentials() = runTest {
        coEvery { api.status(any()) } returns AbsStatusDto(
            isInit = true,
            language = "en-us",
            serverVersion = "2.25.1",
        )

        val error = runCatching {
            repository.connectWithPassword(
                AbsConnectionRequest("https://books.example.test", "reader", "secret"),
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertTrue(error?.message.orEmpty().contains("2.26.0"))
        coVerify(exactly = 0) { api.login(any(), any(), any()) }
    }

    @Test
    fun addsHttpSchemeToBareTrustedServerAddress() = runTest {
        val statusConfig = slot<com.krossreg.frostbooksplayer.audiobookshelf.api.AbsServerConfig>()
        coEvery { api.status(capture(statusConfig)) } returns supportedStatus()
        coEvery { api.login(any(), "reader", "secret") } returns successfulAuth()
        coEvery { api.authorize(any()) } returns successfulAuth()

        val profile = repository.connectWithPassword(
            AbsConnectionRequest(
                "raspberrypi.tail4670f9.ts.net:13378/audiobookshelf",
                "reader",
                "secret",
                allowCleartext = true,
            ),
        )

        assertEquals("http://raspberrypi.tail4670f9.ts.net:13378/audiobookshelf", statusConfig.captured.baseUrl)
        assertEquals(statusConfig.captured.baseUrl, profile.baseUrl)
    }

    @Test
    fun addsHttpsSchemeToBareServerAddressWhenHttpIsDisabled() = runTest {
        val statusConfig = slot<com.krossreg.frostbooksplayer.audiobookshelf.api.AbsServerConfig>()
        coEvery { api.status(capture(statusConfig)) } returns supportedStatus()
        coEvery { api.login(any(), "reader", "secret") } returns successfulAuth()
        coEvery { api.authorize(any()) } returns successfulAuth()

        repository.connectWithPassword(
            AbsConnectionRequest("books.example.test/audiobookshelf", "reader", "secret"),
        )

        assertEquals("https://books.example.test/audiobookshelf", statusConfig.captured.baseUrl)
    }

    @Test
    fun rejectsOpenIdCallbackWithWrongStateBeforeTokenExchange() = runTest {
        val request = AbsOpenIdRequest(
            profileId = "profile",
            baseUrl = "https://books.example.test",
            allowCleartext = false,
            verifier = "verifier",
            state = "expected",
            authorizationUrl = "https://identity.example.test/authorize?state=expected",
            serverVersion = "2.26.0",
            customHeaders = emptyMap(),
        )

        val error = runCatching {
            repository.completeOpenId(
                request,
                Uri.parse("frostbooks://audiobookshelf/oauth?state=wrong&code=code"),
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertTrue(error?.message.orEmpty().contains("state", ignoreCase = true))
        coVerify(exactly = 0) { api.openIdCallback(any(), any(), any(), any()) }
    }

    @Test
    fun concurrentUnauthorizedRequestsRefreshOnlyOnce() = runTest {
        val profile = AbsProfileEntity(
            id = "profile",
            baseUrl = "https://books.example.test/proxy",
            displayName = "Server",
            serverVersion = "2.26.0",
            authMode = "PASSWORD",
        )
        database.getAudiobookshelfDao().upsertProfile(profile)
        credentials.saveCredentials(profile.id, "old-access", "refresh")
        coEvery { api.refresh(any(), "refresh") } coAnswers {
            delay(50)
            AbsAuthResponseDto(user = AbsUserDto(accessToken = "new-access", refreshToken = "new-refresh"))
        }

        val results = coroutineScope {
            List(2) {
                async {
                    repository.authorized { config ->
                        if (config.accessToken == "old-access") {
                            throw AudiobookshelfHttpException(401, "expired")
                        }
                        config.accessToken
                    }
                }
            }.awaitAll()
        }

        assertEquals(listOf("new-access", "new-access"), results)
        coVerify(exactly = 1) { api.refresh(any(), "refresh") }
    }

    @Test
    fun expiredJwtRefreshesBeforeSendingTheRequest() = runTest {
        val expired = "header." + java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"exp\":1}".toByteArray()) + ".signature"
        seedCredentials(expired)
        coEvery { api.refresh(any(), "refresh") } returns successfulAuth()

        val token = repository.authorized { it.accessToken }

        assertEquals("access", token)
        assertEquals("access", repository.authorizedConfig().accessToken)
        coVerify(exactly = 1) { api.refresh(any(), "refresh") }
    }

    @Test
    fun cancellingCallerStillPersistsRotatedRefreshToken() = runTest {
        seedCredentials("old-access")
        val refreshing = CompletableDeferred<Unit>()
        val finishRefresh = CompletableDeferred<Unit>()
        coEvery { api.refresh(any(), "refresh") } coAnswers {
            refreshing.complete(Unit)
            finishRefresh.await()
            AbsAuthResponseDto(user = AbsUserDto(accessToken = "new-access", refreshToken = "rotated"))
        }
        val caller = launch {
            repository.authorized<Unit> { throw AudiobookshelfHttpException(401, "expired") }
        }
        refreshing.await()
        caller.cancel()
        finishRefresh.complete(Unit)
        caller.join()

        assertEquals(AbsCredentials("new-access", "rotated"), credentials.credentials("profile"))
    }

    @Test
    fun refreshNetworkFailureKeepsCredentialsForNextAttempt() = runTest {
        seedCredentials("old-access")
        coEvery { api.refresh(any(), "refresh") } throws java.io.IOException("offline")
        val error = runCatching {
            repository.authorized<Unit> { throw AudiobookshelfHttpException(401, "expired") }
        }.exceptionOrNull()
        assertTrue(error is java.io.IOException)
        assertEquals(AbsCredentials("old-access", "refresh"), credentials.credentials("profile"))

        coEvery { api.refresh(any(), "refresh") } returns successfulAuth()
        assertEquals("access", repository.authorized {
            if (it.accessToken == "old-access") throw AudiobookshelfHttpException(401, "expired")
            it.accessToken
        })
    }

    @Test
    fun reconnectReusesCurrentMirrorsAndRemovesOrphans() = runTest {
        coEvery { api.status(any()) } returns supportedStatus()
        coEvery { api.login(any(), any(), any()) } returns successfulAuth()
        coEvery { api.authorize(any()) } returns successfulAuth()
        val request = AbsConnectionRequest("https://books.example.test", "reader", "secret")
        val profile = repository.connectWithPassword(request)
        val dao = database.getCollectionDao()
        val retained = dao.insert(com.krossreg.frostbooksplayer.core.db.CollectionEntity(
            name = "Saga", path = "audiobookshelf-group://${profile.id}/library/series/saga",
        ))
        dao.insert(com.krossreg.frostbooksplayer.core.db.CollectionEntity(
            name = "Saga", path = "audiobookshelf-group://old-profile/library/series/saga",
        ))
        val local = dao.insert(com.krossreg.frostbooksplayer.core.db.CollectionEntity(
            name = "Saga", path = "content://local/saga", isUserCreated = true,
        ))

        repository.connectWithPassword(request)
        assertEquals(setOf(retained, local), dao.getAllCollectionsSync().map { it.id }.toSet())
        repository.disconnect()
        assertEquals(listOf(local), dao.getAllCollectionsSync().map { it.id })
    }

    @Test
    fun disconnectCleansOrphanMirrorsWithoutAnActiveProfile() = runTest {
        val dao = database.getCollectionDao()
        dao.insert(com.krossreg.frostbooksplayer.core.db.CollectionEntity(
            name = "Saga", path = "audiobookshelf-group://old/library/series/saga",
        ))
        repository.disconnect()
        assertTrue(dao.getAllCollectionsSync().isEmpty())
    }

    private suspend fun seedCredentials(accessToken: String) {
        database.getAudiobookshelfDao().upsertProfile(AbsProfileEntity(
            id = "profile", baseUrl = "https://books.example.test", displayName = "Server",
            serverVersion = "2.26.0", authMode = "PASSWORD",
        ))
        credentials.saveCredentials("profile", accessToken, "refresh")
    }

    private fun supportedStatus() = AbsStatusDto(
        isInit = true,
        language = "en-us",
        serverVersion = "2.36.0",
    )

    private fun successfulAuth() = AbsAuthResponseDto(
        user = AbsUserDto(username = "reader", accessToken = "access", refreshToken = "refresh"),
    )

    private class MemoryCredentialStore : AudiobookshelfCredentialStore {
        private val auth = mutableMapOf<String, AbsCredentials>()
        private val headers = mutableMapOf<String, Map<String, String>>()
        private var pending: String? = null

        @Synchronized override fun credentials(profileId: String) = auth[profileId]
        @Synchronized override fun saveCredentials(profileId: String, accessToken: String, refreshToken: String?) {
            auth[profileId] = AbsCredentials(accessToken, refreshToken)
        }
        @Synchronized override fun customHeaders(profileId: String) = headers[profileId].orEmpty()
        @Synchronized override fun saveCustomHeaders(profileId: String, headers: Map<String, String>) {
            this.headers[profileId] = headers
        }
        @Synchronized override fun pendingOpenId() = pending
        @Synchronized override fun savePendingOpenId(json: String) { pending = json }
        @Synchronized override fun clearPendingOpenId() { pending = null }
        @Synchronized override fun clear(profileId: String) {
            auth.remove(profileId)
            headers.remove(profileId)
        }
    }
}
