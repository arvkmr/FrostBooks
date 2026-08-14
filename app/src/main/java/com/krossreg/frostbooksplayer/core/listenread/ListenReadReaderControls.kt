package com.krossreg.frostbooksplayer.core.listenread

import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.objects.State

interface AudiobookTransport {
    val isPlaying: Boolean
    fun play()
    fun pause()
    fun previousChapter()
    fun nextChapter()
}

class AudioBookPlayerTransport(private val player: AudioBookPlayer) : AudiobookTransport {
    override val isPlaying: Boolean
        get() = player.state == State.PLAYING

    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun previousChapter() = player.previous()
    override fun nextChapter() = player.skip()
}

class ListenReadReaderControls(private val transport: AudiobookTransport) {
    fun togglePlayPause() {
        if (transport.isPlaying) transport.pause() else transport.play()
    }

    fun previousChapter() = transport.previousChapter()

    fun nextChapter() = transport.nextChapter()
}
