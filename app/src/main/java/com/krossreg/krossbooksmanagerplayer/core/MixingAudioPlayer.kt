package com.krossreg.krossbooksmanagerplayer.core



interface MixingAudioPlayer {

    var volume:Float

    var state: State
    val currentPlayTime:Float
    val currentPlay: AudioFile?
    val currentPlayDuration:Float
    var playbackRate: Float
    fun seekToFile(fileIndex: Int)
    /**
     *
     * Implement this listener to receive play controls from FeedAudioPlayer
     */

    fun addAudioAsset(play: AudioFile)

    fun addAudioAssets(play: List<AudioFile>)

    fun play()

    fun pause()

    fun skip()

    fun seekTo(seconds: Float)

    fun flush()

    fun flushAndIncludeCurrent(bTrue:Boolean)

    fun destroy()

    /**
     *
     * Implement this listener to keep track of tracks being played
     */

    interface EventListener {

        /**
         * This event will be triggered when this item is cached and is ready for immediate playback
         * @param play The play item
         */
        fun onPlayItemReadyForPlayback(play: AudioFile)

        /**
         * This event will be triggered when next item begins playback. The previous item may still be playing if crossfading is enabled
         * @param play The item that started playback
         * @param bufferingTime Buffering time for this track
         * @param waitingTime Time the user waited
         */
        fun onPlayItemBeganPlayback(play: AudioFile)

        /**
         * Triggered every time player state is changed
         * @param playerState New player state from [MixingAudioPlayer] Static state variables
         */
        fun onPlayerStateChanged(playerState: State)

        /**
         * Triggered every 500ms for progress updates on current playing item
         * @param play The track being played
         * @param elapsedTime time elapsed in seconds
         * @param duration Total duration in seconds
         */
        fun onProgressUpdate(play: AudioFile, elapsedTime: Float, duration: Float)

        /**
         * Triggered after a play item has finished playing or is ending soon. The item may still be playing if crossfading is enabled and the play reason is REACHED_END
         * @param play The item finishing playback
         * @param reason Reason for completion
         * @param error Contains exception if the play stopped because of an error
         */
        fun onPlayItemFinishedPlayback(play: AudioFile, reason: Int, error: Exception?)

        /**
         * Triggered if the player failed to prepare this item for playback
         * @param play Invalid item
         * @param error Error
         */
        fun onPlayFailedToPrepare(play: AudioFile, error: Exception)


    }

    var mEventListener: EventListener?

    companion object {

        /**
         * Reason that a track ended playback
         */

        const val PLAY_COMPLETION_REACHED_END = 0
        const val PLAY_COMPLETION_SKIPPED = 1
        const val PLAY_COMPLETION_FLUSHED = 2
        const val PLAY_COMPLETION_ERROR = 3

    }


}
