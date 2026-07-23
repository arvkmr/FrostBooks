package com.krossreg.frostbooksplayer.core.narration

import com.neuphonic.neutts.NeuTtsEmotion
import com.neuphonic.neutts.NeuTtsSpeaker
import kotlinx.coroutines.flow.StateFlow

data class ReaderNarrationSegment(
    val id: String,
    val chapterIndex: Int,
    val start: Int,
    val end: Int,
    val text: String,
    val emotion: NeuTtsEmotion,
    val isDialogue: Boolean = false,
    val paragraphId: String = "",
    val pauseAfterMs: Int = 0,
    val cues: List<ReaderNarrationCue> = emptyList(),
)

data class ReaderNarrationCue(
    val id: String,
    val chapterIndex: Int,
    val start: Int,
    val end: Int,
    val text: String,
    val paragraphId: String = "",
)

sealed interface ReaderNarrationState {
    data object Idle : ReaderNarrationState
    data object Loading : ReaderNarrationState
    data class Buffering(val bufferedAudioMs: Long) : ReaderNarrationState
    data class Playing(val bufferedAudioMs: Long) : ReaderNarrationState
    data object Paused : ReaderNarrationState
    data class Failed(val message: String) : ReaderNarrationState
}

interface ReaderNarrationListener {
    fun onSegmentStarted(segment: ReaderNarrationSegment) = Unit
    fun onNarrationComplete() = Unit
    fun onPlaybackStateChanged(isPlaying: Boolean) = Unit
    fun onFailure(message: String) = Unit
}

interface ReaderNarrationEngine {
    val state: StateFlow<ReaderNarrationState>
    val isNarrating: Boolean
    val isPlaying: Boolean
    val bufferedAudioMs: Long

    suspend fun start(segments: List<ReaderNarrationSegment>, speaker: NeuTtsSpeaker)
    fun enqueue(segments: List<ReaderNarrationSegment>)
    fun finishNarration()
    fun pause()
    fun resume()
    fun stop()
    suspend fun unload()
    fun addListener(listener: ReaderNarrationListener)
    fun removeListener(listener: ReaderNarrationListener)
}
