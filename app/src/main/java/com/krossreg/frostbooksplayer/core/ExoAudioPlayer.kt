package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player

import java.util.LinkedList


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

    override var playbackRate = 1f
        set(newRate) {
            field = newRate
            mPlayer.player.setPlaybackSpeed(field)
        }

    constructor(
        context: Context,
        listener: MixingAudioPlayer.EventListener,
        looper: Looper
    ) : this(context, looper) {
        mEventListener = listener
    }

    fun setMixingAudioPlayerEventListener(listener: MixingAudioPlayer.EventListener?) {
        mEventListener = listener
    }


    private var mPlayer: ExoAudioPlayer.PlayAndPlayer = PlayAndPlayer()
    private var primaryPlayerListener: Player.Listener? = null

    override var state = State.READY_TO_PLAY

    override var mEventListener: MixingAudioPlayer.EventListener? = null

    private val mQueuedAudioAssets = LinkedList<AudioFile>()
    private var mContext: Context? = null


    private var mMainHandler: Handler? = null

    // Track pending seek position when seek is called before player is ready
    private var pendingSeekPosition: Float? = null

    override val currentPlay: AudioFile?
        get() {
            return mPlayer.play
        }

    override val currentPlayTime: Float
        get() {
            return mPlayer.player.currentPosition.toFloat() / 1000f
        }

    override val currentPlayDuration: Float
        get() {
            val d = mPlayer.player.duration
            if (d < 0) {
                return 0f
            }
            return d.toFloat() / 1000f
        }

    private val primaryEventListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            Log.d(
                "ExoAudioPlayer",
                "Primary player state changed to " + exoplayerStateToString(state)
            )

            if (state == Player.STATE_READY) {
                // player is beginning/resuming playback

                // Apply pending seek if one was requested before the player was ready
                pendingSeekPosition?.let { position ->
                    Log.d("ExoAudioPlayer", "Applying pending seek to $position seconds")
                    mPlayer.player.seekTo((position * 1000).toLong())
                    pendingSeekPosition = null
                }

                // make sure we're watching the player elapse
                mMainHandler?.sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
                
                if (this@ExoAudioPlayer.state != State.PLAYING && !bPaused) {
                    updateToState(State.PLAYING)
                }

                val primaryPlay = mPlayer.play
                if (mEventListener != null && primaryPlay != null) {
                    if (!mPlayer.bStartHasBeenReported) {
                        mPlayer.bStartHasBeenReported = true
                        mEventListener?.onPlayItemBeganPlayback(primaryPlay)
                    }
                }
            } else if (state == Player.STATE_BUFFERING) {
                updateToState(State.STALLED)
            } else if (state == Player.STATE_ENDED) {
                val finishedPlay = mPlayer.play
                if (finishedPlay != null) {
                    mEventListener?.onPlayItemFinishedPlayback(finishedPlay, MixingAudioPlayer.PLAY_COMPLETION_REACHED_END, null)
                }
                loadNextAndPlay()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                updateToState(State.PLAYING)
            } else {
                if (bPaused) {
                    updateToState(State.PAUSED)
                } else if (mPlayer.player.playbackState == Player.STATE_IDLE || mPlayer.player.playbackState == Player.STATE_ENDED) {
                    // ignore
                } else {
                    updateToState(State.READY_TO_PLAY)
                }
            }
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
        mPlayer.player.addListener(primaryEventListener)


        Log.d("ExoAudioPlayer", "Exoplayer is up")
        state = State.READY_TO_PLAY
        mMainHandler = object : Handler(looper) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    UPDATE_MESSAGE -> {
                        val currentPlay = mPlayer.play
                        if (currentPlay != null && mPlayer.player.playbackState == Player.STATE_READY) {
                            mEventListener?.onProgressUpdate(
                                currentPlay,
                                mPlayer.player.currentPosition.toFloat() / 1000f,
                                mPlayer.player.duration.toFloat() / 1000f
                            )
                        }
                        removeMessages(UPDATE_MESSAGE)
                        sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
                    }
                    CANCEL_MESSAGE -> removeMessages(UPDATE_MESSAGE)
                }
            }
        }
    }

    private fun enThread(r: Runnable): Boolean {
        val handler = mMainHandler ?: return false
        if (handler.looper != Looper.myLooper()) {
            handler.post(r)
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

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun createSimpleExoPlayer(looper: Looper): ExoPlayer {
        return ExoPlayer.Builder(mContext!!)
            .setLooper(looper)
            .setSeekBackIncrementMs(30000)
            .setSeekForwardIncrementMs(30000)
            .build()
    }

    override fun flush() {
        mQueuedAudioAssets.clear()
    }

    override fun flushAndIncludeCurrent(bTrue: Boolean) {
        mQueuedAudioAssets.clear()
        if (bTrue) {
            pendingSeekPosition = null
            mPlayer.player.stop()
            mPlayer.player.clearMediaItems()
            mPlayer.play = null
        }
    }

    private fun createMediaSource(url: String): MediaItem {
        return MediaItem.fromUri(url)
    }

    override fun seekTo(seconds: Float) {
        Log.d("ExoAudioPlayer", "seekTo($seconds) - player state: ${exoplayerStateToString(mPlayer.player.playbackState)}")
        
        // If player is buffering, store the seek position and apply it when ready
        if (mPlayer.player.playbackState == Player.STATE_BUFFERING) {
            Log.d("ExoAudioPlayer", "Player is buffering, storing pending seek position")
            pendingSeekPosition = seconds
            return
        }

        mPlayer.player.seekTo((seconds * 1000).toLong())
    }

    override fun addAudioAsset(play: AudioFile) {
        Log.d("ExoAudioPlayer", "adding new audio asset $play")
        mQueuedAudioAssets.add(play)
        if (mPlayer.player.playbackState == Player.STATE_IDLE || mPlayer.player.playbackState == Player.STATE_ENDED || mPlayer.play == null) {
            loadNextAndPlay(false)
        }
    }

    override fun addAudioAssets(play: List<AudioFile>) {
        mQueuedAudioAssets.addAll(play)
        if (mPlayer.player.playbackState == Player.STATE_IDLE || mPlayer.player.playbackState == Player.STATE_ENDED || mPlayer.play == null) {
            loadNextAndPlay(false)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun createMediaSource(file: AudioFile): MediaItem {
        Log.d("ExoAudioPlayer", "createMediaSource for ${file.name}, book=${file.album}")
        
        val metadataBuilder = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(file.name)
            .setArtist(file.artist)
            .setAlbumTitle(file.album)
            .setIsPlayable(true)
            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .setDurationMs((file.durationinSecs * 1000).toLong())
        
        file.cover?.let {
            metadataBuilder.setArtworkData(it, androidx.media3.common.MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        // Use a unique Media ID combining path and start time to ensure 
        // ExoPlayer treats different chapters in the same file as distinct items.
        val uniqueId = "${file.path}_${file.startTimeMs}"

        val builder = MediaItem.Builder()
            .setUri(file.path)
            .setMediaId(uniqueId)
            .setMediaMetadata(metadataBuilder.build())
        
        // Always apply clipping if startTimeMs is set or if duration is defined
        val clippingBuilder = MediaItem.ClippingConfiguration.Builder()
        clippingBuilder.setStartPositionMs(file.startTimeMs)
        
        val durationMs = (file.durationinSecs * 1000).toLong()
        if (durationMs > 0) {
            clippingBuilder.setEndPositionMs(file.startTimeMs + durationMs)
        }
        
        builder.setClippingConfiguration(clippingBuilder.build())
        
        return builder.build()
    }

    private fun loadNextAndPlay(playWhenReady: Boolean = true): Boolean {
        Log.d("ExoAudioPlayer", "trying to load primary player")
        if (mQueuedAudioAssets.size > 0) {
            val file = mQueuedAudioAssets.poll()
            if (file != null) {
                val source = createMediaSource(file)
                mPlayer.play = file
                mPlayer.player.setMediaItem(source)
                mPlayer.player.prepare()
                mPlayer.player.playWhenReady = playWhenReady
                Log.d("ExoAudioPlayer", "Loaded a song into player, playWhenReady=$playWhenReady")
                return true
            }
        } else {
            Log.d("ExoAudioPlayer", "Nothing to load into primary player")
        }
        return false
    }

    override fun play() {
        Log.d("ExoAudioPlayer", "Play")
        bPaused = false
        mMainHandler?.sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
        
        val player = mPlayer.player
        if (mPlayer.play != null) {
            // If an item is already loaded, just play it.
            // Don't call loadNextAndPlay here because it polls the queue and resets position.
            if (player.playbackState == Player.STATE_ENDED) {
                loadNextAndPlay(true)
            } else {
                player.play()
            }
        } else {
            // Nothing loaded, try to get the first item from the queue
            loadNextAndPlay(true)
        }
    }

    override fun pause() {
        Log.d("ExoAudioPlayer", "Pause")
        bPaused = true
        mMainHandler?.sendEmptyMessage(CANCEL_MESSAGE)
        mPlayer.player.pause()
        updateToState(State.PAUSED)
    }

    override fun skip() {
        bPaused = false
        mMainHandler?.sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
        
        // If we are currently playing a clipped item, and there are more items in the queue,
        // we should move to the next item immediately.
        loadNextAndPlay()
    }

    override fun seekToFile(fileIndex: Int) {
        Log.e("ExoAudioPlayer", "seekToFile not fully implemented for Queue")
    }

    val exoPlayer: ExoPlayer
        get() = mPlayer.player

    inner class PlayAndPlayer {
        lateinit var player: ExoPlayer
        var play: AudioFile? = null
            set(value) {
                field = value
                bStartHasBeenReported = false
            }
        var bStartHasBeenReported = false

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
                    ", startHasBeenReported: " + bStartHasBeenReported + " }"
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
