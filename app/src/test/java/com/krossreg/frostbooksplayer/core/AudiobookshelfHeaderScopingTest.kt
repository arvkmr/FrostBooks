package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiobookshelfHeaderScopingTest {
    private val privateHeaders = mapOf("Authorization" to "Bearer secret", "X-Proxy" to "key")

    @Test
    fun hlsRequestsReceiveHeadersOnlyForConfiguredOrigin() {
        assertEquals(
            privateHeaders,
            audiobookshelfHeadersForUri(
                "https://books.example.test/hls/segment.aac",
                "https://books.example.test/proxy/session.m3u8",
                privateHeaders,
            ),
        )
        assertTrue(
            audiobookshelfHeadersForUri(
                "https://cdn.example.test/segment.aac",
                "https://books.example.test/proxy/session.m3u8",
                privateHeaders,
            ).isEmpty(),
        )
        assertTrue(
            audiobookshelfHeadersForUri(
                "http://books.example.test/segment.aac",
                "https://books.example.test/proxy/session.m3u8",
                privateHeaders,
            ).isEmpty(),
        )
    }
}
