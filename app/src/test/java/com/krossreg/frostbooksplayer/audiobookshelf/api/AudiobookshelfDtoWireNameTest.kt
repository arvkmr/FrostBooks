package com.krossreg.frostbooksplayer.audiobookshelf.api

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression net for the release-build Gson/R8 breakage: every wire-facing field is
 * pinned by @SerializedName, so serialization must keep emitting server-contract keys
 * no matter what happens to Kotlin property names. If an annotation is removed and a
 * field stops matching its wire name, these assertions fail.
 */
class AudiobookshelfDtoWireNameTest {
    private val gson = Gson()

    @Test
    fun outboundPayloadsUseServerContractKeys() {
        val sync = gson.toJson(AbsSessionSyncDto(currentTime = 12.5, timeListened = 3L, duration = 90.0))
        assertEquals("""{"currentTime":12.5,"timeListened":3,"duration":90.0}""", sync)

        val local = gson.toJson(
            AbsLocalSessionDto(
                id = "session",
                libraryItemId = "item",
                displayTitle = "Book",
                displayAuthor = "Author",
                duration = 90.0,
                deviceInfo = AbsDeviceInfoDto(
                    clientVersion = "1",
                    deviceId = "device",
                    deviceName = "Phone",
                    manufacturer = "Maker",
                    model = "Model",
                    sdkVersion = 36,
                ),
                timeListening = 3L,
                startTime = 10.0,
                currentTime = 13.0,
                startedAt = 1_000L,
                updatedAt = 4_000L,
            ),
        )
        assertTrue(local.contains("\"libraryItemId\":\"item\""))
        assertTrue(local.contains("\"playMethod\":3"))
        assertTrue(local.contains("\"timeListening\":3"))
        assertTrue(local.contains("\"startTime\":10.0"))
        assertTrue(local.contains("\"updatedAt\":4000"))

        val progress = gson.toJson(
            AbsProgressUpdateDto(currentTime = 10.0, duration = 90.0, ebookProgress = 0.5, isFinished = false),
        )
        assertEquals(
            """{"currentTime":10.0,"duration":90.0,"ebookProgress":0.5,"isFinished":false}""",
            progress,
        )

        val bookmark = gson.toJson(AbsBookmarkMutationDto(title = "Chapter 4", time = 61.25))
        assertEquals("""{"title":"Chapter 4","time":61.25}""", bookmark)

        val play = gson.toJson(
            AbsPlayRequestDto(
                supportedMimeTypes = listOf("audio/mpeg"),
                deviceInfo = AbsDeviceInfoDto(
                    clientVersion = "1.0.6",
                    deviceId = "device",
                    deviceName = "name",
                    manufacturer = "maker",
                    model = "model",
                    sdkVersion = 36,
                ),
            ),
        )
        assertTrue(play.contains("\"mediaPlayer\":\"FrostBooks\""))
        assertTrue(play.contains("\"forceDirectPlay\":false"))
        assertTrue(play.contains("\"forceTranscode\":false"))
        assertTrue(play.contains("\"supportedMimeTypes\":[\"audio/mpeg\"]"))
        assertTrue(play.contains("\"clientName\":\"FrostBooks\""))
        assertTrue(play.contains("\"clientVersion\":\"1.0.6\""))
        assertTrue(play.contains("\"sdkVersion\":36"))
    }

    @Test
    fun inboundPayloadsBindThroughExplicitNames() {
        val session = gson.fromJson(
            """
            {"id":"sess","sessionId":"sess","mediaPlayer":"FrostBooks","duration":120.0,
             "currentTime":30.0,"playMethod":0,
             "audioTracks":[{"index":0,"startOffset":0.0,"duration":120.0,
                             "contentUrl":"/s/f/1.mp3","mimeType":"audio/mpeg"}],
             "chapters":[{"id":0,"start":0.0,"end":120.0,"title":"Full book"}]}
            """.trimIndent(),
            AbsPlaybackSessionDto::class.java,
        )
        assertEquals("sess", session.id)
        assertEquals(120.0, session.duration, 0.0)
        assertEquals(0, session.playMethod)
        assertEquals(1, session.audioTracks?.size)
        assertEquals("/s/f/1.mp3", session.audioTracks?.single()?.contentUrl)
        assertEquals("Full book", session.chapters?.single()?.titleOrEmpty())

        val item = gson.fromJson(
            """
            {"id":"item","libraryId":"lib","mediaType":"book","addedAt":1,"updatedAt":2,
             "media":{"metadata":{"title":"T","authorName":"A","series":[{"id":"s","name":"Saga"}],
                                  "isbn":"9781774248188","asin":"B0BJ353T7J"},
                      "duration":60.0,
                      "ebookFile":{"ino":"ino-1","metadata":{"filename":"b.epub","ext":"epub"},
                                   "size":10,"mimeType":"application/epub+zip"}},
             "progress":{"currentTime":5.0,"duration":60.0,"isFinished":false,"lastUpdate":3}}
            """.trimIndent(),
            AbsLibraryItemDto::class.java,
        )
        assertEquals(2L, item.updatedAt)
        assertEquals("T", item.media?.metadata?.title)
        assertEquals("Saga", item.media?.metadata?.series?.single()?.nameOrEmpty())
        assertEquals("9781774248188", item.media?.metadata?.isbn)
        assertEquals("B0BJ353T7J", item.media?.metadata?.asin)
        assertEquals("ino-1", item.media?.ebookFile?.inoOrEmpty())
        assertEquals(5.0, item.progress?.currentTime ?: -1.0, 0.0)
        assertEquals(3L, item.progress?.lastUpdate)

        val status = gson.fromJson(
            """{"isInit":true,"language":"en-us","serverVersion":"2.36.0","authMethods":["openid"]}""",
            AbsStatusDto::class.java,
        )
        assertEquals(true, status.isInit)
        assertEquals("2.36.0", status.serverVersionOrEmpty())
    }

    @Test
    fun openIdPendingStateRoundTripsThroughPrefsJson() {
        val request = AbsOpenIdRequestForTest
        val json = gson.toJson(request)
        val restored = gson.fromJson(json, AbsOpenIdRequest::class.java)
        assertEquals(request, restored)
    }

    private companion object {
        // Constructed via Gson-free defaults so equality also covers nullable fields.
        val AbsOpenIdRequestForTest = com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsOpenIdRequest(
            profileId = "profile",
            baseUrl = "https://books.example.test",
            allowCleartext = false,
            verifier = "verifier",
            state = "state",
            authorizationUrl = "https://id.example.test/authorize",
            serverVersion = "2.36.0",
            customHeaders = mapOf("X-Proxy" to "key"),
        )
    }
}

private typealias AbsOpenIdRequest = com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsOpenIdRequest
