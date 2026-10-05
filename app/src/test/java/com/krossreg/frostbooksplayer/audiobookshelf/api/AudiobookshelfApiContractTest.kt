package com.krossreg.frostbooksplayer.audiobookshelf.api

import com.google.gson.Gson
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AudiobookshelfApiContractTest {
    private lateinit var server: MockWebServer
    private lateinit var api: OkHttpAudiobookshelfApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = OkHttpAudiobookshelfApi(
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build(),
            Gson(),
        )
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun reverseProxyPathAndScopedHeadersArePreserved() = runTest {
        server.enqueue(MockResponse().setBody("""{"isInit":true,"language":"en-us","serverVersion":"2.26.3"}"""))
        val config = config(
            accessToken = "secret-access-token",
            customHeaders = mapOf("X-Proxy-Key" to "proxy-secret", "Authorization" to "not-allowed"),
        )

        api.status(config)

        val request = server.takeRequest()
        assertEquals("/bookshelf/status", request.path)
        assertEquals("proxy-secret", request.getHeader("X-Proxy-Key"))
        assertEquals("Bearer secret-access-token", request.getHeader("Authorization"))
        assertFalse(request.requestUrl!!.query.orEmpty().contains("secret-access-token"))
    }

    @Test
    fun loginRequestsReturnTokensWithoutPuttingCredentialsInUrl() = runTest {
        server.enqueue(MockResponse().setBody("""{"user":{"username":"reader","accessToken":"access","refreshToken":"refresh"}}"""))

        val result = api.login(config(), "reader", "password with spaces")

        val request = server.takeRequest()
        assertEquals("/bookshelf/login", request.path)
        assertEquals("true", request.getHeader("x-return-tokens"))
        assertTrue(request.body.readUtf8().contains("password with spaces"))
        assertEquals("access", result.user?.accessToken)
    }

    @Test
    fun paginationAndRangeDownloadMatchServerContract() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[],"total":0,"limit":100,"page":3}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 512-515/516")
                .setBody("done"),
        )

        api.libraryItems(config(), "library-id", 3, 100)
        api.stream(config(), "api/items/item-id/file/99/download", 512).use { response ->
            assertEquals(206, response.statusCode)
            assertEquals("done", response.input.bufferedReader().readText())
        }

        assertEquals(
            "/bookshelf/api/libraries/library-id/items?limit=100&page=3&minified=1&include=progress",
            server.takeRequest().path,
        )
        val download = server.takeRequest()
        assertEquals("/bookshelf/api/items/item-id/file/99/download", download.path)
        assertEquals("bytes=512-", download.getHeader("Range"))
    }

    @Test
    fun playbackAdvertisesMedia3MimeTypesSoSupportedBooksDirectPlay() = runTest {
        server.enqueue(MockResponse().setBody("""{"id":"session","playMethod":0,"audioTracks":[]}"""))

        api.startPlayback(
            config(accessToken = "token"),
            "item-id",
            AbsPlayRequestDto(
                supportedMimeTypes = listOf("audio/mpeg", "audio/mp4", "audio/flac"),
                deviceInfo = AbsDeviceInfoDto(
                    clientVersion = "1",
                    deviceId = "device",
                    deviceName = "Phone",
                    manufacturer = "Maker",
                    model = "Model",
                    sdkVersion = 36,
                ),
            ),
        )

        val request = server.takeRequest()
        val json = Gson().fromJson(request.body.readUtf8(), com.google.gson.JsonObject::class.java)
        assertEquals("/bookshelf/api/items/item-id/play", request.path)
        assertEquals(
            listOf("audio/mpeg", "audio/mp4", "audio/flac"),
            json.getAsJsonArray("supportedMimeTypes").map { it.asString },
        )
    }

    @Test
    fun downloadedPlaybackUsesTheLocalSessionEndpoint() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))

        api.syncLocalSession(
            config(accessToken = "token"),
            AbsLocalSessionDto(
                id = "f62cff1a-e5a7-4ba8-8e8a-3989abff3b71",
                libraryItemId = "item-id",
                displayTitle = "The Book",
                displayAuthor = "The Author",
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
        )

        val request = server.takeRequest()
        val json = Gson().fromJson(request.body.readUtf8(), com.google.gson.JsonObject::class.java)
        assertEquals("/bookshelf/api/session/local", request.path)
        assertEquals("item-id", json["libraryItemId"].asString)
        assertEquals(3, json["playMethod"].asInt)
        assertEquals(30L, json["timeListening"].asLong)
        assertEquals(150.0, json["currentTime"].asDouble, 0.0)
    }

    @Test
    fun redirectsAreNotFollowedAndCrossOriginTargetsAreRejected() = runTest {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://attacker.invalid/status"))

        val error = runCatching { api.status(config()) }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun openIdStartUsesPkceAndTheAudiobookshelfNativeClientContract() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "https://identity.example.test/authorize?state=expected-state"),
        )

        val redirect = api.openIdStart(config(), "challenge", "frostbooks://audiobookshelf/oauth")

        val request = server.takeRequest()
        assertEquals("https://identity.example.test/authorize?state=expected-state", redirect)
        assertEquals("challenge", request.requestUrl?.queryParameter("code_challenge"))
        assertEquals("S256", request.requestUrl?.queryParameter("code_challenge_method"))
        assertEquals("Audiobookshelf-App", request.requestUrl?.queryParameter("client_id"))
        assertEquals("frostbooks://audiobookshelf/oauth", request.requestUrl?.queryParameter("redirect_uri"))
    }

    @Test
    fun optionalServerListsMayBeNullWithoutDeserializerFailure() = runTest {
        server.enqueue(MockResponse().setBody("""{"libraries":null}"""))

        assertNull(api.libraries(config()).libraries)
    }

    @Test
    fun uploadStreamsFilesWithAudiobookshelfMultipartFields() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        val progress = mutableListOf<Pair<Long, Long>>()

        api.upload(
            config(accessToken = "token"),
            AbsUploadRequest(
                title = "The Book",
                author = "The Author",
                series = "The Series",
                libraryId = "library-id",
                folderId = "folder-id",
                files = listOf(
                    AbsUploadFile(
                        filename = "chapter 01.mp3",
                        contentType = "audio/mpeg",
                        contentLength = 5,
                        openStream = { "audio".byteInputStream() },
                    ),
                ),
                onProgress = { uploaded, total -> progress += uploaded to total },
            ),
        )

        val request = server.takeRequest()
        val body = request.body.readUtf8()
        assertEquals("/bookshelf/api/upload", request.path)
        assertTrue(request.getHeader("Content-Type").orEmpty().startsWith("multipart/form-data; boundary="))
        assertTrue(body.contains("name=\"title\""))
        assertTrue(body.contains("The Book"))
        assertTrue(body.contains("name=\"library\""))
        assertTrue(body.contains("library-id"))
        assertTrue(body.contains("name=\"folder\""))
        assertTrue(body.contains("folder-id"))
        assertTrue(body.contains("name=\"0\"; filename=\"chapter 01.mp3\""))
        assertTrue(body.contains("audio"))
        assertEquals(0L to 5L, progress.first())
        assertEquals(5L to 5L, progress.last())
    }

    @Test
    fun librariesExposeUploadFolderNames() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"libraries":[{"id":"library-id","name":"Books","mediaType":"book","folders":[{"id":"folder-id","fullPath":"/media/audiobooks"}]}]}""",
            ),
        )

        val folder = api.libraries(config()).libraries!!.single().folders!!.single()

        assertEquals("folder-id", folder.id)
        assertEquals("audiobooks", folder.displayName)
    }

    private fun config(
        accessToken: String? = null,
        customHeaders: Map<String, String> = emptyMap(),
    ) = AbsServerConfig(
        profileId = "profile",
        baseUrl = server.url("/bookshelf/").toString().trimEnd('/'),
        accessToken = accessToken,
        customHeaders = customHeaders,
    )
}
