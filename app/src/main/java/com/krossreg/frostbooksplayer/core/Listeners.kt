package com.krossreg.frostbooksplayer.core

import android.graphics.Bitmap




/**
 * Current state of the player.

 */
enum class State {
    /**
     * This state indicates that the player is waiting for the Feed.fm servers to tell it what the
     * next song should be.
     */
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

/**
 * When a book's like status changes, this listener is notified.
 *
 * @see addLikeStatusChangeListener
 */

fun interface LikeStatusChangeListener {
    fun onLikeStatusChanged(audioFile: AudioFile)
}



internal interface NotificationDataListener {
    fun onPendingIntentChanged()

    fun onNotificationStyleChanged()

    fun onArtWorkChanged(bitmap: Bitmap)
}


