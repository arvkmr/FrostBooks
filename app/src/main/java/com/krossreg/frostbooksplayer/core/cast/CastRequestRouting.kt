package com.krossreg.frostbooksplayer.core.cast

/**
 * Pure request-line parsing for [MediaCastServer]'s LAN endpoints.
 *
 * Routing used to test `requestLine.contains("/file")` against the entire request line, so a
 * query value carrying that substring reached the file handler from a different endpoint. Route
 * selection is a plain string decision with no Android dependencies, so it lives here where
 * `CastRequestRoutingTest` can cover it.
 */
internal object CastRequestRouting {

    enum class Endpoint {
        TTS_STREAM,
        TTS,
        FMP4_STREAM,
        HLS_INIT,
        HLS_PLAYLIST,
        HLS_SEGMENT,
        FILE,
        ART,
        TEST,
        UNKNOWN,
    }

    /**
     * The request target's path, with the query string removed.
     *
     * A request line is `METHOD SP request-target SP HTTP/1.1`; anything after the second space
     * is the protocol version and never part of the path.
     */
    fun pathOf(requestLine: String): String =
        requestLine.substringAfter(' ', "")
            .substringBefore(' ')
            .substringBefore('?')

    /** Order matters: `/tts/stream` is a distinct endpoint from the `/tts.wav` one-shot. */
    fun endpointOf(requestLine: String): Endpoint {
        val path = pathOf(requestLine)
        return when {
            path == "/tts/stream" -> Endpoint.TTS_STREAM
            path.startsWith("/tts") -> Endpoint.TTS
            path.startsWith("/fmp4/stream") -> Endpoint.FMP4_STREAM
            path.startsWith("/hls/init") -> Endpoint.HLS_INIT
            path.startsWith("/hls/playlist") -> Endpoint.HLS_PLAYLIST
            path.startsWith("/hls/segment") -> Endpoint.HLS_SEGMENT
            path.startsWith("/file") -> Endpoint.FILE
            path.startsWith("/art") -> Endpoint.ART
            path == "/test" -> Endpoint.TEST
            else -> Endpoint.UNKNOWN
        }
    }
}
