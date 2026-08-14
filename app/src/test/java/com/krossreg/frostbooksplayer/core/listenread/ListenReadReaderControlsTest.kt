package com.krossreg.frostbooksplayer.core.listenread

import org.junit.Assert.assertEquals
import org.junit.Test

class ListenReadReaderControlsTest {
    @Test
    fun `center toggles audiobook and sides change audiobook chapter`() {
        val transport = FakeTransport()
        val controls = ListenReadReaderControls(transport)

        controls.togglePlayPause()
        controls.nextChapter()
        controls.previousChapter()
        controls.togglePlayPause()

        assertEquals(listOf("play", "next", "previous", "pause"), transport.calls)
    }

    private class FakeTransport : AudiobookTransport {
        override var isPlaying = false
        val calls = mutableListOf<String>()

        override fun play() {
            calls += "play"
            isPlaying = true
        }

        override fun pause() {
            calls += "pause"
            isPlaying = false
        }

        override fun previousChapter() {
            calls += "previous"
        }

        override fun nextChapter() {
            calls += "next"
        }
    }
}
