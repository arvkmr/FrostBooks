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
     *
     * The target may arrive in origin-form (`/art.png?id=7`) or absolute-form
     * (`http://192.168.1.5:41234/art.png?id=7`). RFC 7230 requires a server to accept both, and
     * the routing this replaced matched a bare substring so it happened to tolerate absolute-form
     * by accident; parsing the path made that tolerance disappear and any client sending
     * absolute-form started getting 404s.
     */
    fun pathOf(requestLine: String): String {
        val target = requestLine.substringAfter(' ', "")
            .substringBefore(' ')
            .substringBefore('?')
        if (!target.contains("://")) return target
        // Absolute-form: drop scheme and authority, keeping the path (empty path means "/").
        val afterAuthority = target.substringAfter("://").substringAfter('/', "")
        return "/$afterAuthority"
    }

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
