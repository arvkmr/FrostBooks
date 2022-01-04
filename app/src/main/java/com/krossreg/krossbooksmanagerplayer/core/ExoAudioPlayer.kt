package com.krossreg.krossbooksmanagerplayer.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import com.google.android.exoplayer2.*

import com.google.android.exoplayer2.audio.AudioRendererEventListener
import com.google.android.exoplayer2.decoder.DecoderCounters

import java.util.LinkedList

/**
 * TODO:
 * volume ramp goes out of whack if you pause during crossfade
 * if the player volume is adjusted during a crossfade, the faders don't take
 * that new volume into account.
 * can the player be paused while stalled or buffering?
 * a song either fails to prepare or starts and then either errors out or completes
 */

class ExoAudioPlayer
/**
 * Creates new instance of, with a [Context] that is provided
 * to the ExoPlayer instances. The player starts out in the
 * READY_TO_PLAY state.
 *
 * @param context Context provided to ExoPlayer instances
 * @param looper Looper to be used
 */
(context: Context, looper: Looper) : MixingAudioPlayer {

    private var bPaused: Boolean = false

    /**
     * Return current playback volume, which is between 0 and 1
     *
     * @return playback volume
     */

    /**
     * Set the playback volume, the value should be between 0 and 1
     */
    override var volume = 1f
        set(newVolume) {

            field = newVolume
            mPlayer.player.volume = field
        }

    /**
     * Creates new instance of, with a [Context] that is provided
     * to the ExoPlayer instances. The player starts out in the
     * READY_TO_PLAY state.
     *
     *
     * This constructor additionally registers the given event listener
     * with the new instance.
     * @param context  Context provided to ExoPlayer instances
     * @param listener event listener that is registered upon construction
     * @param looper Looper to use
     */

    constructor(context: Context, listener: MixingAudioPlayer.EventListener, looper: Looper) : this(
        context,
        looper
    ) {
        mEventListener = listener
    }

    /**
     * Event listener for Mixing Audio Player. Any previously assigned listener
     * is removed.
     *
     *
     * NOTE: at the moment, the onProgressUpdate callback will occur in a new
     * thread.
     *
     * @param listener assign listener to receive events
     */
    fun setMixingAudioPlayerEventListener(listener: MixingAudioPlayer.EventListener?) {
        mEventListener = listener
    }


    private var mPlayer = PlayAndPlayer()
    private val primaryPlayerListener: Player.Listener? = null

    /**
     * Get current state of ExoMixingAudio Player.
     *
     * @return current state of the player
     */
    override var state: State = State.READY_TO_PLAY

    override var mEventListener: MixingAudioPlayer.EventListener? = null

    private val mQueuedAudioAssets = LinkedList<AudioFile>()
    private var mContext: Context? = null


    private lateinit var mMainHandler: Handler


    /**
     * Returns currently Playing Song or null
     *
     * @return currently playing song, or null
     */
    override val currentPlay: AudioFile?
        get() = mPlayer.play

    /**
     * Get current play time in Seconds
     *
     * @return Current play time in seconds
     */
    override val currentPlayTime: Float
        get() = if (mPlayer.play == null) {
            0.0f
        } else mPlayer.player.currentPosition.toFloat() / 1000.0f

    /**
     * Get duration of current song
     *
     * @return duration of song, in seconds
     */

    override val currentPlayDuration: Float
        get() = if (mPlayer.play == null) {
            0.0f
        } else mPlayer.player.duration / 1000.0f

    /**
     * Listener that watches events coming from the primary player
     */
    private val primaryEventListener = object : Player.Listener {
        override fun onLoadingChanged(isLoading: Boolean) {
            Log.d(
                "ExoAudioPlayer",
                "primary player is " + (if (isLoading) "still" else "done") + " loading"
            )
        }


        override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) {
            // 1 = idle
            // 2 = buffering
            // 3 = ready
            // 4 = ended
            Log.d(
                "ExoAudioPlayer",
                "Primary player state changed to " + exoplayerStateToString(playbackState) + " (exoplayer.playWhenReady = " + playWhenReady + ")"
            )

            if (playbackState == Player.STATE_READY && playWhenReady) {
                // player is beginning/resuming playback

                // make sure we're watching the player elapse
                mMainHandler.sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
                // Don't call update to state because we only want to set state not announce yet.
                var bAnnounceStateChange = false
                if (state != State.PLAYING) {
                    bAnnounceStateChange = true
                    Log.d(
                        "ExoAudioPlayer",
                        "Changing state " + stateToString(state) + " -> " + stateToString(State.PLAYING)
                    )
                    state = State.PLAYING

                }

                val primaryPlay = mPlayer.play
                if (mEventListener != null && primaryPlay != null) {

                    if (!mPlayer.bStartHasBeenReported) {
                        mPlayer.bStartHasBeenReported = true
                        mEventListener?.onPlayItemBeganPlayback(primaryPlay)

                    }

                }
                //announce state has changed.
                if (bAnnounceStateChange) {
                    mEventListener?.onPlayerStateChanged(state)
                }

            } else if (playbackState == Player.STATE_READY) {
                if (bPaused) {
                    updateToState(State.PAUSED)

                } else {
                    updateToState(State.READY_TO_PLAY)

                    val primaryPlay = mPlayer.play

                    if (primaryPlay != null) {
                        mEventListener?.onPlayItemReadyForPlayback(primaryPlay)
                    }
                }

            } else if (playbackState == Player.STATE_BUFFERING) {
                updateToState(State.STALLED)

            } else if (playbackState == Player.STATE_IDLE) {
                if (bPaused) {
                    updateToState(State.PAUSED)
                }

            } else if (playbackState == Player.STATE_ENDED) {

                loadNextAndPlay()

            }

        }

        override fun onPlayerError(error: PlaybackException) {

            val play = mPlayer.play
            val err: java.lang.Exception? =
                error ?: java.lang.Exception("Exoplayer failed to play this track")

            // To unload the primary player, we're going to call 'skipCurrent', but
            // that method kicks off an 'onPlayItemEndedPlayback' event. So, if we
            // haven't reported an 'onPlayItemBeganPlayback' event by now, create
            // a fake one and send it off to clients.
            if (!mPlayer.bStartHasBeenReported) {
                mPlayer.bStartHasBeenReported = true

                var waitingTime: Long = -1


                mEventListener?.onPlayItemBeganPlayback(play!!)
            }




        }

        override fun onSeekProcessed() {

        }
    }



    override fun destroy() {
        mPlayer.player.release()
        flush()
    }

    init {
        mContext = context

        Log.d("ExoAudioPlayer", "Exoplayer is Starting up")
        mPlayer.player = createSimpleExoPlayer(looper)
        //mPrimaryPlayer.player.setAudioDebugListener(FeedAudioRendererEventListener("primary"))
        mPlayer.player.addListener(primaryEventListener)


        Log.d("ExoAudioPlayer", "Exoplayer is up")
        state = State.READY_TO_PLAY
        mMainHandler = object : Handler(looper) {

            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    UPDATE_MESSAGE -> {
                        removeMessages(UPDATE_MESSAGE)
                        sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
                    }

                    CANCEL_MESSAGE -> removeMessages(UPDATE_MESSAGE)
                }
            }

        }


    }


    /**
     * Utility function that returns true if the current looper doesn't match mMainHandler's looper,
     * or false if not. If the looper doesn't match, then the runnable is posted to the mMainHandler.
     *
     * @param r Runnable to execute in mMainHandler if current looper doesn't match mMainHandler's looper
     * @return true if the Runnable was posted to mMainHandler's looper
     */


    private fun enThread(r: Runnable): Boolean {
        if (mMainHandler.looper != Looper.myLooper()) {
            mMainHandler.post(r)
            Log.d("ExoAudioPlayer", "Switching thread to main for this call")
            return true
        } else {
            return false
        }
    }


    private fun updateToState(newState: State): Boolean {
        if (newState == state) {
            Log.d(
                "ExoAudioPlayer",
                "ignoring transition to the same state (" + stateToString(newState) + ")"
            )
            return false
        }


        Log.d(
            "ExoAudioPlayer",
            "Changing state " + stateToString(state) + " -> " + stateToString(newState)
        )

        state = newState

        mEventListener?.onPlayerStateChanged(newState)

        return true
    }


    private fun createSimpleExoPlayer(looper: Looper): ExoPlayer {
        return ExoPlayer.Builder(mContext!!).setLooper(looper).build()
    }


    override fun flush() {

    }

    override fun flushAndIncludeCurrent(bTrue: Boolean) {

    }


    private fun createMediaSource(url: String): MediaItem {

        return MediaItem.fromUri(url)
    }


    /**
     * Seek current song to this duration.
     * @param position Position in seconds
     */
    override fun seekTo(position: Float) {
        mPlayer.player.seekTo(position.toLong())
    }


    /**
     * Add an Audio file to the playlist.
     *
     * @param audioFile new file to play
     */

    override fun addAudioAsset(audioFile: AudioFile) {

        Log.d("ExoAudioPlayer", "adding new audio asset $audioFile")

        mQueuedAudioAssets.add(audioFile)
        loadNextAndPlay()
    }

    override fun addAudioAssets(files: List<AudioFile>) {
        mQueuedAudioAssets.addAll(files)
        loadNextAndPlay()
    }

    /**
     * Load the next available media in primary player
     *
     * @return false when there is no asset to load.
     */
    private fun loadNextAndPlay(): Boolean {
        Log.d("ExoAudioPlayer", "trying to load primary player")
        if (mQueuedAudioAssets.size > 0) {
            val file = mQueuedAudioAssets.poll()
            if (file != null) {
                val source = createMediaSource(file.path)
                mPlayer.play = file
                mPlayer.player.setMediaItem(source)
                mPlayer.player.prepare()
                mPlayer.player.playWhenReady = true
                Log.d("ExoAudioPlayer", "Loaded a song into player, and playing when ready")
                return true
            }
        } else {
            Log.d("ExoAudioPlayer", "Nothing to load into primary player")
        }
        return false

    }


    /**
     * Starts or resumes playback
     */

    override fun play() {

        Log.d("ExoAudioPlayer", "Play")

        mPlayer.player.play()
    }


    /**
     * Pause current playback
     */
    override fun pause() {
        Log.d("ExoAudioPlayer", "Pause")
        if (state == State.READY_TO_PLAY || state == State.PAUSED) {
            // nothing to pause
            return
        }

        bPaused = true
        mMainHandler.sendEmptyMessage(CANCEL_MESSAGE)
        mPlayer.player.playWhenReady = false
        updateToState(State.PAUSED)
    }

    /**
     * Skip current
     */
    override fun skip() {

        bPaused = false
        mMainHandler.sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
        loadNextAndPlay()
    }


    /**
     * This method runs on UI thread to:
     * 1. periodically send out 'elapsed' events to clients
     * 2. kick off loading of the next song once the current song has loaded
     * enough bytes to ensure playback
     * 3. begin fading out the current song
     * 4. end the current song, due to endTrim
     */

    inner class PlayAndPlayer {

        lateinit var player: ExoPlayer
        var play: AudioFile? = null              // Play that matches object in SimpleExoPlayer
        var bStartHasBeenReported = false   // true after we've sent out onPlayItemBeganPlayback()

        override fun toString(): String {
            val playerState = "{ state: \"" + exoplayerStateToString(player.playbackState) +
                    ", buffPercentage: " + player.bufferedPercentage +
                    ", buffPosition: " + player.bufferedPosition +
                    ", currentPosition: " + player.currentPosition +
                    ", duration: " + player.duration +
                    ", playWhenReady: " + player.playWhenReady +
                    " }"

            return "{ play: " + play +
                    ", player: " + playerState +
                    ", startHasBeenReported: " + bStartHasBeenReported +""
        }
    }

    companion object {

        private const val UPDATE_MESSAGE = 1
        private const val CANCEL_MESSAGE = 2
        private const val UPDATE_INTERVAL = 500

        private fun stateToString(state: State): String {
            when (state) {
                State.PAUSED -> return "STATE_PAUSED"
                State.PLAYING -> return "STATE_PLAYING"
                State.READY_TO_PLAY -> return "STATE_READY_TO_PLAY"
                State.STALLED -> return "STATE_STALLED"
                State.COMPLETED -> return "STATE_COMPLETED"
            }

            return "** unknown state **"
        }

        private fun exoplayerStateToString(state: Int): String {
            when (state) {
                1 -> return "IDLE"
                2 -> return "BUFFERING"
                3 -> return "READY"
                4 -> return "ENDED"
            }
            return "** unknown state **"
        }
    }

}