package com.krossreg.frostbooksplayer.core.objects


/**
 * Current state of the player.

 */
enum class State {

    READY_TO_PLAY,
    /**
     * This state indicates the player is actively playing music.
     */
    PLAYING,
    /**
     * This state indicates the player has been paused
     */
    PAUSED,
    /**
     * This state indicates the player is waiting for music data to be returned to continue playback.
     */
    STALLED,

    /**
     * This state indicates everything has completed
     */
    COMPLETED
}



/**
 * This interface supports clients that want to be informed when the player's
 * state changes.
 *
 * @see State
 */

fun interface StateListener {

    /**
     * A call to this indicates the player has changed to the provided state from a different
     * state.
     *
     * @param state the net state of the player.
     */

    fun onStateChanged(state: State)
}


interface PlayListener {

    fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float,
        totalElapsedTime: Float,
        totalDuration: Float
    )

    fun onBookStarted(file: AudioFile, book: AudioBook)
}


