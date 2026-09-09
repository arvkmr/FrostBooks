package com.krossreg.frostbooksplayer.core.cast

import com.krossreg.frostbooksplayer.core.cast.CastRequestRouting.Endpoint
import org.junit.Assert.assertEquals
import org.junit.Test

class CastRequestRoutingTest {

    @Test
    fun realEndpointsRouteToTheirHandlers() {
        assertEquals(Endpoint.TTS_STREAM, CastRequestRouting.endpointOf("GET /tts/stream?auth=t HTTP/1.1"))
        assertEquals(Endpoint.TTS, CastRequestRouting.endpointOf("GET /tts.wav?text=hi&auth=t HTTP/1.1"))
        assertEquals(Endpoint.FMP4_STREAM, CastRequestRouting.endpointOf("GET /fmp4/stream.mp4?token=s&auth=t HTTP/1.1"))
        assertEquals(Endpoint.HLS_INIT, CastRequestRouting.endpointOf("GET /hls/init.mp4?token=s&auth=t HTTP/1.1"))
        assertEquals(Endpoint.HLS_PLAYLIST, CastRequestRouting.endpointOf("GET /hls/playlist.m3u8?token=s&auth=t HTTP/1.1"))
        assertEquals(Endpoint.HLS_SEGMENT, CastRequestRouting.endpointOf("GET /hls/segment.aac?token=s&seq=3&auth=t HTTP/1.1"))
        assertEquals(Endpoint.ART, CastRequestRouting.endpointOf("GET /art.png?id=7&auth=t HTTP/1.1"))
        assertEquals(Endpoint.TEST, CastRequestRouting.endpointOf("GET /test HTTP/1.1"))
    }

    @Test
    fun everyFileExtensionReachesTheFileHandler() {
        listOf(".m4b", ".mp3", ".mp4").forEach { ext ->
            assertEquals(
                "/file$ext should route to the file handler",
                Endpoint.FILE,
                CastRequestRouting.endpointOf("GET /file$ext?ch=2&token=s&auth=t HTTP/1.1"),
            )
        }
    }

    @Test
    fun headRequestsRouteLikeGets() {
        assertEquals(Endpoint.FILE, CastRequestRouting.endpointOf("HEAD /file.m4b?ch=0&token=s&auth=t HTTP/1.1"))
    }

    /**
     * The bug this object exists to prevent: routing on `requestLine.contains("/file")` sent an
     * art request whose query happened to carry that substring into the file handler.
     */
    @Test
    fun queryValuesCannotHijackRouting() {
        assertEquals(
            Endpoint.ART,
            CastRequestRouting.endpointOf("GET /art.png?id=7&x=/file.m4b&auth=t HTTP/1.1"),
        )
        assertEquals(
            Endpoint.TEST,
            CastRequestRouting.endpointOf("GET /test?probe=/hls/segment.aac HTTP/1.1"),
        )
        assertEquals(
            Endpoint.UNKNOWN,
            CastRequestRouting.endpointOf("GET /nope?path=/file.m4b&auth=t HTTP/1.1"),
        )
    }

    @Test
    fun ttsStreamIsDistinctFromTheOneShotEndpoint() {
        // Both start with "/tts"; ordering must keep them apart.
        assertEquals(Endpoint.TTS_STREAM, CastRequestRouting.endpointOf("GET /tts/stream HTTP/1.1"))
        assertEquals(Endpoint.TTS, CastRequestRouting.endpointOf("GET /tts.wav HTTP/1.1"))
    }

    @Test
    fun pathStopsAtTheQueryAndTheProtocolVersion() {
        assertEquals("/file.m4b", CastRequestRouting.pathOf("GET /file.m4b?ch=1&auth=t HTTP/1.1"))
        assertEquals("/test", CastRequestRouting.pathOf("GET /test HTTP/1.1"))
    }

    @Test
    fun malformedRequestLinesAreNotRouted() {
        assertEquals(Endpoint.UNKNOWN, CastRequestRouting.endpointOf(""))
        assertEquals(Endpoint.UNKNOWN, CastRequestRouting.endpointOf("GET"))
        assertEquals(Endpoint.UNKNOWN, CastRequestRouting.endpointOf("/file.m4b?auth=t"))
    }
}
