package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import com.krossreg.frostbooksplayer.utils.ImageUtils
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

    private var bPaused: Boolean = true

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
            if (!enThread { mPlayer.player.volume = field }) {
                mPlayer.player.volume = field
            }
        }

    override var playbackRate = 1f
        set(newRate) {
            field = newRate
            if (!enThread { mPlayer.player.setPlaybackSpeed(field) }) {
                mPlayer.player.setPlaybackSpeed(field)
            }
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

    // Stores the entire list of chapters logically
    private val mTrackList = mutableListOf<AudioFile>()

    // Maps a file path to its actual ExoPlayer Window/MediaItem Index
    private val mPathToWindowIndex = mutableMapOf<String, Int>()

    private var mContext: Context? = null


    private var mMainHandler: Handler? = null
    private val mCallbackHandler = Handler(Looper.getMainLooper())

    private var mCachedPositionMs: Long = 0
    private var mCachedDurationMs: Long = 0

    // Track pending seek position when seek is called before player is ready
    private var pendingSeekPosition: Float? = null

    override val currentPlay: AudioFile?
        get() {
            return mPlayer.play
        }

    override val currentPlayTime: Float
        get() {
            val play = mPlayer.play ?: return mCachedPositionMs.toFloat() / 1000f
            return (mCachedPositionMs - play.startTimeMs).toFloat() / 1000f
        }

    override val currentPlayDuration: Float
        get() {
            val play = mPlayer.play ?: return mCachedDurationMs.toFloat() / 1000f
            return play.durationinSecs.takeIf { it > 0f } ?: (mCachedDurationMs.toFloat() / 1000f)
        }

    private val primaryEventListener = object : Player.Listener {

        // Listen for native playlist transitions (e.g., skips or natural chapter completions)
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // If we naturally finished the previous file, report it
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                mPlayer.play?.let {
                    if (!mPlayer.bFinishHasBeenReported) {
                        mPlayer.bFinishHasBeenReported = true
                        mCallbackHandler.post {
                            mEventListener?.onPlayItemFinishedPlayback(it, MixingAudioPlayer.PLAY_COMPLETION_REACHED_END, null)
                        }
                    }
                }
            }

            mediaItem?.mediaId?.let { path ->
                // Only resolve when no chapter is set (e.g. initial play) or on natural
                // auto-advance. When seekToFile has already set mPlayer.play (the common
                // case for seeks and skips), trust that explicit assignment — resolving
                // by currentPosition while the seek is still in-flight can pick the wrong
                // chapter for multi-chapter M4B files.
                if (mPlayer.play == null || reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    val candidates = mTrackList.filter { it.path == path }
                    val newPlay = if (candidates.size > 1) {
                        val currentPos = mPlayer.player.currentPosition
                        candidates.lastOrNull { currentPos >= it.startTimeMs } ?: candidates.first()
                    } else {
                        candidates.firstOrNull()
                    }
                    if (newPlay != null) {
                        mPlayer.play = newPlay
                    }
                }
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) {
                // Apply pending seek mathematically using our custom seekTo
                pendingSeekPosition?.let { position ->
                    seekTo(position) 
                    pendingSeekPosition = null
                }
                mMainHandler?.sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())

                if (this@ExoAudioPlayer.state != State.PLAYING && !bPaused) {
                    updateToState(State.PLAYING)
                } else if (bPaused && this@ExoAudioPlayer.state != State.PAUSED) {
                    // After a paused prepare (e.g. resumeRestored) the state lands at
                    // STALLED from the BUFFERING transition. Move to PAUSED so the UI
                    // does not show indeterminate seek bars.
                    updateToState(State.PAUSED)
                }

                val primaryPlay = mPlayer.play
                if (mEventListener != null && primaryPlay != null) {
                    if (!mPlayer.bStartHasBeenReported) {
                        mPlayer.bStartHasBeenReported = true
                        mCallbackHandler.post {
                            mEventListener?.onPlayItemBeganPlayback(primaryPlay)
                        }
                    }
                }
            } else if (state == Player.STATE_BUFFERING) {
                updateToState(State.STALLED)
            } else if (state == Player.STATE_ENDED) {
                val finishedPlay = mPlayer.play
                if (finishedPlay != null && !mPlayer.bFinishHasBeenReported) {
                    mPlayer.bFinishHasBeenReported = true
                    mCallbackHandler.post {
                        mEventListener?.onPlayItemFinishedPlayback(finishedPlay, MixingAudioPlayer.PLAY_COMPLETION_REACHED_END, null)
                    }
                }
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
        if (!enThread { destroy() }) {
            mPlayer.player.release()
            flush()
        }
    }

    init {
        mContext = context
        val latch = java.util.concurrent.CountDownLatch(1)
        
        mMainHandler = object : Handler(looper) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    UPDATE_MESSAGE -> {
                        val currentFile = mPlayer.play
                        if (mPlayer.player.playbackState != Player.STATE_IDLE) {
                            mCachedPositionMs = mPlayer.player.currentPosition
                            mCachedDurationMs = mPlayer.player.duration
                        }
                        
                        if (currentFile != null && mPlayer.player.playbackState == Player.STATE_READY) {

                            val absolutePosMs = mCachedPositionMs

                            // 1. Report start if not already reported
                            if (!mPlayer.bStartHasBeenReported) {
                                mPlayer.bStartHasBeenReported = true
                                mCallbackHandler.post {
                                    mEventListener?.onPlayItemBeganPlayback(currentFile)
                                }
                            }
                            
                            // 2. Detect natural chapter transitions (same physical file)
                            val chapterEndMs = currentFile.startTimeMs + (currentFile.durationinSecs * 1000).toLong()
                            if (currentFile.durationinSecs > 0 && absolutePosMs >= chapterEndMs) {
                                // Report finish of current chapter
                                if (!mPlayer.bFinishHasBeenReported) {
                                    mPlayer.bFinishHasBeenReported = true
                                    mCallbackHandler.post {
                                        mEventListener?.onPlayItemFinishedPlayback(currentFile, MixingAudioPlayer.PLAY_COMPLETION_REACHED_END, null)
                                    }
                                }

                                // If paused by listener (e.g. sleep timer), stop here
                                if (bPaused) {
                                    removeMessages(UPDATE_MESSAGE)
                                    return
                                }

                                val currentIndex = mTrackList.indexOf(currentFile)
                                if (currentIndex != -1 && currentIndex < mTrackList.size - 1) {
                                    val nextFile = mTrackList[currentIndex + 1]
                                    if (nextFile.path == currentFile.path) {
                                        // Seamlessly cross into the next chapter
                                        mPlayer.play = nextFile
                                        // Next loop will report start
                                    }
                                }
                            }
                            
                            // 3. Report progress relative to the current chapter
                            val activeFile = mPlayer.play!!
                            val relativePosSec = (absolutePosMs - activeFile.startTimeMs) / 1000f
                            val durationSec = activeFile.durationinSecs.takeIf { it > 0 } ?: (mPlayer.player.duration.toFloat() / 1000f)
                            
                            // Don't let relative position exceed duration for reporting
                            val clampedRelativePos = if (activeFile.durationinSecs > 0) {
                                relativePosSec.coerceIn(0f, activeFile.durationinSecs)
                            } else {
                                relativePosSec
                            }

                            mCallbackHandler.post {
                                mEventListener?.onProgressUpdate(activeFile, clampedRelativePos, durationSec)
                            }
                        }
                        removeMessages(UPDATE_MESSAGE)
                        sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
                    }
                    CANCEL_MESSAGE -> removeMessages(UPDATE_MESSAGE)
                }
            }
        }

        mMainHandler?.post {
            Log.d("ExoAudioPlayer", "Exoplayer is Starting up on ${Thread.currentThread().name}")
            mPlayer.player = createSimpleExoPlayer(looper)
            mPlayer.player.addListener(primaryEventListener)
            Log.d("ExoAudioPlayer", "Exoplayer is up")
            latch.countDown()
        }
        
        try {
            // Block constructor until player is initialized on its looper thread
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Log.e("ExoAudioPlayer", "Player initialization timed out", e)
        }
        
        state = State.READY_TO_PLAY
    }

    private fun enThread(r: Runnable): Boolean {
        val handler = mMainHandler ?: return false
        if (handler.looper != Looper.myLooper()) {
            handler.post(r)
            Log.d("ExoAudioPlayer", "Switching thread to player looper for this call")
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
        mCallbackHandler.post {
            mEventListener?.onPlayerStateChanged(newState)
        }
        return true
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun createSimpleExoPlayer(looper: Looper): ExoPlayer {
        val player = ExoPlayer.Builder(mContext!!)
            .setLooper(looper)
            .setSeekBackIncrementMs(30000)
            .setSeekForwardIncrementMs(30000)
            .build()

        // Prevent expensive exact seeking which causes stalls on large M4B/MP3 files
        player.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
        return player
    }

    override fun flush() {
        if (!enThread { flush() }) {
            mTrackList.clear()
            mPathToWindowIndex.clear()
            mPlayer.player.clearMediaItems()
            mPlayer.play = null
            mPlayer.bStartHasBeenReported = false
            mPlayer.bFinishHasBeenReported = false
        }
    }

    override fun flushAndIncludeCurrent(bTrue: Boolean) {
        if (!enThread { flushAndIncludeCurrent(bTrue) }) {
            if (bTrue) {
                mTrackList.clear()
                mPathToWindowIndex.clear()
                pendingSeekPosition = null
                mPlayer.player.stop()
                mPlayer.player.clearMediaItems()
                mPlayer.play = null
                mPlayer.bStartHasBeenReported = false
                mPlayer.bFinishHasBeenReported = false
            }
        }
    }

    override fun addAudioAsset(play: AudioFile) {
        addAudioAssets(listOf(play))
    }

    override fun addAudioAssets(play: List<AudioFile>) {
        if (!enThread { addAudioAssets(play) }) {
            android.util.Log.d("MINI", "addAudioAssets: Adding ${play.size} tracks")
            val startWindowIndex = mPlayer.player.mediaItemCount
            
            // Group consecutive chapters that share the same file path into single MediaItems
            val mediaItemsToAdd = mutableListOf<MediaItem>()
            var currentPath = ""
            
            for ((idx, file) in play.withIndex()) {
                if (!mTrackList.contains(file)) {
                    mTrackList.add(file)
                }
                android.util.Log.d("MINI", "Track $idx: ${file.name}, path: ${file.path}, pos: ${file.elapsedSeconds}")
                
                // Only create a new MediaItem when the actual physical file path changes
                if (file.path != currentPath) {
                    currentPath = file.path
                    val metadataBuilder = androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(file.album)
                        .setArtist(file.artist)
                        .setIsPlayable(true)
                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)

                    file.cover?.let { bytes ->
                        if (ImageUtils.isValidImageData(bytes)) {
                            metadataBuilder.setArtworkData(bytes, androidx.media3.common.MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        }
                    }
                    
                    val item = MediaItem.Builder()
                        .setUri(currentPath)
                        .setMediaId(currentPath)
                        .setMediaMetadata(metadataBuilder.build())
                        // We intentionally avoid standard ClippingConfiguration here.
                        // Instead, we manually calculate offsets within physical files 
                        // to eliminate performance bottlenecks on large media files.
                        .build()
                    
                    mediaItemsToAdd.add(item)
                }
            }
            
            mPlayer.player.addMediaItems(mediaItemsToAdd)
            
            // Map unique paths to their ExoPlayer window index
            var windowOffset = 0
            var lastPath = ""
            for (file in play) {
                if (file.path != lastPath) {
                    mPathToWindowIndex[file.path] = startWindowIndex + windowOffset
                    windowOffset++
                    lastPath = file.path
                }
            }

            if (mPlayer.player.playbackState == Player.STATE_IDLE || mPlayer.player.playbackState == Player.STATE_ENDED) {
                mPlayer.player.prepare()
            }
        }
    }

    override fun play() {
        if (!enThread { play() }) {
            bPaused = false
            mMainHandler?.sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())

            if (mPlayer.player.playbackState == Player.STATE_IDLE) {
                mPlayer.player.prepare()
            }
            mPlayer.player.play()
        }
    }

    override fun skip() {
        if (!enThread { skip() }) {
            bPaused = false
            mMainHandler?.sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
            
            val currentFile = mPlayer.play
            if (currentFile != null) {
                val currentIndex = mTrackList.indexOf(currentFile)
                if (currentIndex != -1 && currentIndex < mTrackList.size - 1) {
                    seekToFile(currentIndex + 1)
                    return
                }
            }
            
            if (mPlayer.player.hasNextMediaItem()) mPlayer.player.seekToNextMediaItem()
        }
    }

    override fun seekToFile(fileIndex: Int) {
        if (!enThread { seekToFile(fileIndex) }) {
            android.util.Log.d("MINI", "seekToFile: index $fileIndex, trackList size: ${mTrackList.size}")
            if (fileIndex < 0 || fileIndex >= mTrackList.size) {
                android.util.Log.e("MINI", "seekToFile: index out of bounds!")
                return
            }
            
            val file = mTrackList[fileIndex]
            mPlayer.play = file
            mPlayer.bStartHasBeenReported = false // Reset so the UI updates
            
            val windowIndex = mPathToWindowIndex[file.path] ?: 0
            val absolutePositionMs = file.startTimeMs
            
            android.util.Log.d("MINI", "seekToFile: Target found: ${file.name}, path ${file.path}, window $windowIndex, absPos $absolutePositionMs")
            mPlayer.player.seekTo(windowIndex, absolutePositionMs)
        }
    }

    override fun seekTo(seconds: Float) {
        val start = System.currentTimeMillis()
        android.util.Log.d("PERF", "ExoAudioPlayer.seekTo starting")
        if (!enThread { seekTo(seconds) }) {
            android.util.Log.d("PERF", "ExoAudioPlayer.seekTo (inner) finished in ${System.currentTimeMillis() - start}ms")
            android.util.Log.d("MINI", "seekTo: $seconds seconds")
            val currentFile = mPlayer.play
            
            if (currentFile == null) {
                android.util.Log.d("MINI", "seekTo: currentFile is NULL, seeking to ${seconds * 1000}ms in current window")
                mPlayer.player.seekTo((seconds * 1000).toLong())
                return
            }

            if (mPlayer.player.playbackState == Player.STATE_BUFFERING) {
                android.util.Log.d("MINI", "seekTo: Player is buffering, setting pending seek to $seconds")
                pendingSeekPosition = seconds
                return
            }

            // Calculate the absolute position in the physical file
            val windowIndex = mPathToWindowIndex[currentFile.path] ?: mPlayer.player.currentMediaItemIndex
            val absolutePositionMs = currentFile.startTimeMs + (seconds * 1000).toLong()
            
            android.util.Log.d("MINI", "seekTo: Executing seek on file ${currentFile.name}, path ${currentFile.path}, window $windowIndex, absPos $absolutePositionMs")
            mPlayer.player.seekTo(windowIndex, absolutePositionMs)
        }
    }


    override fun pause() {
        if (!enThread { pause() }) {
            Log.d("ExoAudioPlayer", "Pause")
            bPaused = true
            mMainHandler?.sendEmptyMessage(CANCEL_MESSAGE)
            mPlayer.player.pause()
            updateToState(State.PAUSED)
        }
    }


    val exoPlayer: ExoPlayer
        get() = mPlayer.player

    inner class PlayAndPlayer {
        lateinit var player: ExoPlayer
        var play: AudioFile? = null
            set(value) {
                if (field != value) {
                    field = value
                    bStartHasBeenReported = false
                    bFinishHasBeenReported = false
                }
            }
        var bStartHasBeenReported = false
        var bFinishHasBeenReported = false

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
