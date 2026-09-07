package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.krossreg.frostbooksplayer.core.playback.PlaybackManifest
import androidx.media3.common.Player
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.MixingAudioPlayer
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.utils.ImageUtils
import java.nio.ByteBuffer
import java.net.URI


class ExoAudioPlayer
/**
 * Creates new instance of, with a [Context] that is provided
 * to the ExoPlayer instances. The player starts out in the
 * READY_TO_PLAY state.
 *
 * @param context Context provided to ExoPlayer instances
 * @param looper Looper to be used
 */
(context: Context, looper: Looper, minimumSilenceDurationSeconds: Int = DEFAULT_MINIMUM_SILENCE_DURATION_SECONDS) :
    MixingAudioPlayer {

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

    /**
     * Enables Media3's audio-sink silence skipper for local audiobook playback.
     * This must run on the player looper, just like every other ExoPlayer mutation.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun setSkipSilenceEnabled(enabled: Boolean) {
        if (!enThread { setSkipSilenceEnabled(enabled) }) {
            mPlayer.player.setSkipSilenceEnabled(enabled)
        }
    }

    /**
     * Updates the minimum duration that qualifies as silence without replacing the
     * ExoPlayer instance that is also used by the media session.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun setMinimumSilenceDurationSeconds(seconds: Int) {
        if (!enThread { setMinimumSilenceDurationSeconds(seconds) }) {
            silenceProcessorChain.setMinimumSilenceDurationUs(seconds.coerceAtLeast(1) * MICROS_PER_SECOND)
            if (mPlayer.player.skipSilenceEnabled) {
                // Media3 drains and flushes its audio pipeline whenever this setting
                // changes. Reapply the enabled state so the new processor is used.
                mPlayer.player.setSkipSilenceEnabled(false)
                mPlayer.player.setSkipSilenceEnabled(true)
            }
        }
    }

    constructor(
        context: Context,
        listener: MixingAudioPlayer.EventListener,
        looper: Looper,
        minimumSilenceDurationSeconds: Int = DEFAULT_MINIMUM_SILENCE_DURATION_SECONDS,
    ) : this(context, looper, minimumSilenceDurationSeconds) {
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
    private var activeManifest: PlaybackManifest? = null
    private val httpDataSourceFactory = DefaultHttpDataSource.Factory()
    @Volatile private var manifestHeaderOrigin: String? = null
    @Volatile private var manifestRequestHeaders: Map<String, String> = emptyMap()

    private val silenceProcessorChain = ConfigurableSilenceSkippingAudioProcessorChain(
        minimumSilenceDurationSeconds.coerceAtLeast(1) * MICROS_PER_SECOND
    )

    private var mContext: Context? = null


    private var mMainHandler: Handler? = null
    private val mCallbackHandler = Handler(Looper.getMainLooper())

    @Volatile private var mCachedPositionMs: Long = 0
    @Volatile private var mCachedDurationMs: Long = 0
    @Volatile private var mCachedMediaItemIndex: Int = 0

    // Track pending seek position when seek is called before player is ready
    private var pendingSeekPosition: Float? = null

    override val currentPlay: AudioFile?
        get() {
            return mPlayer.play
        }

    override val currentPlayTime: Float
        get() {
            activeManifest?.let { manifest ->
                val chapter = mPlayer.play ?: return mCachedPositionMs.toFloat() / 1000f
                // UI callers read this property from the main thread, while ExoPlayer
                // is owned by ExoPlayerThread. Use the player-thread snapshot instead
                // of accessing ExoPlayer directly (Media3 enforces thread affinity).
                val asset = manifest.assets.getOrNull(mCachedMediaItemIndex) ?: return 0f
                val global = asset.startSeconds + mCachedPositionMs / 1000.0
                val logical = manifest.chapters.getOrNull(chapter.index)
                if (logical != null) return (global - logical.startSeconds).coerceAtLeast(0.0).toFloat()
            }
            val play = mPlayer.play ?: return mCachedPositionMs.toFloat() / 1000f
            return (mCachedPositionMs - play.startTimeMs).toFloat() / 1000f
        }

    override val currentPlayDuration: Float
        get() {
            activeManifest?.let { manifest ->
                val chapter = mPlayer.play ?: return manifest.durationSeconds.toFloat()
                manifest.chapters.getOrNull(chapter.index)?.let { return (it.endSeconds - it.startSeconds).toFloat() }
            }
            val play = mPlayer.play ?: return mCachedDurationMs.toFloat() / 1000f
            return play.durationinSecs.takeIf { it > 0f } ?: (mCachedDurationMs.toFloat() / 1000f)
        }

    private val primaryEventListener = object : Player.Listener {

        // Listen for native playlist transitions (e.g., skips or natural chapter completions)
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (activeManifest != null) return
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
                if (
                    mPlayer.play == null ||
                    mPlayer.play?.path != path ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                ) {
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

        override fun onPlayerError(error: PlaybackException) {
            val failedPlay = mPlayer.play
            Log.e("ExoAudioPlayer", "Local playback failed: ${error.errorCodeName}", error)
            updateToState(State.STALLED)
            if (failedPlay != null) {
                mCallbackHandler.post {
                    mEventListener?.onPlayFailedToPrepare(failedPlay, error)
                    mEventListener?.onPlayItemFinishedPlayback(
                        failedPlay,
                        MixingAudioPlayer.PLAY_COMPLETION_ERROR,
                        error,
                    )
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
                // Without this transition the UI keeps rendering the paused/playing
                // glyph after the book finishes (the isPlaying-changed callback below
                // deliberately ignores ENDED), leaving a stale button and position.
                updateToState(State.COMPLETED)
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
                            mCachedMediaItemIndex = mPlayer.player.currentMediaItemIndex
                        }
                        
                        if (currentFile != null && mPlayer.player.playbackState == Player.STATE_READY) {
                            activeManifest?.let { manifest ->
                                reportManifestProgress(manifest)
                                removeMessages(UPDATE_MESSAGE)
                                sendEmptyMessageDelayed(UPDATE_MESSAGE, UPDATE_INTERVAL.toLong())
                                return
                            }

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
        val renderersFactory = SilenceSkippingRenderersFactory(mContext!!, silenceProcessorChain)
        val player = ExoPlayer.Builder(mContext!!)
            .setRenderersFactory(renderersFactory)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(mContext!!).setDataSourceFactory(
                    ResolvingDataSource.Factory(
                        DefaultDataSource.Factory(mContext!!, httpDataSourceFactory),
                    ) { dataSpec ->
                        val scoped = audiobookshelfHeadersForUri(
                            dataSpec.uri.toString(),
                            manifestHeaderOrigin,
                            manifestRequestHeaders,
                        )
                        if (scoped.isEmpty()) dataSpec else dataSpec.buildUpon()
                            .setHttpRequestHeaders(dataSpec.httpRequestHeaders + scoped)
                            .build()
                    },
                ),
            )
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
            activeManifest = null
            manifestHeaderOrigin = null
            manifestRequestHeaders = emptyMap()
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
                activeManifest = null
                manifestHeaderOrigin = null
                manifestRequestHeaders = emptyMap()
                pendingSeekPosition = null
                // Clear the logical selection before stopping the physical
                // player. A synchronous Media3 callback from stop() must not be
                // able to report an item from the queue we are discarding.
                mPlayer.play = null
                mPlayer.bStartHasBeenReported = false
                mPlayer.bFinishHasBeenReported = false
                mPlayer.player.stop()
                mPlayer.player.clearMediaItems()
            }
        }
    }

    /**
     * Replaces the complete logical chapter queue as one operation on ExoPlayer's
     * looper. Keeping flush, enqueue, and initial seek together prevents an old
     * timeline transition from interleaving with a newly selected audiobook.
     */
    fun replaceAudioAssets(play: List<AudioFile>, fileIndex: Int, position: Float) {
        if (!enThread { replaceAudioAssets(play, fileIndex, position) }) {
            flushAndIncludeCurrent(true)
            if (play.isEmpty()) return
            addAudioAssets(play)
            seekToFile(fileIndex.coerceIn(0, play.lastIndex))
            seekTo(position.coerceAtLeast(0f))
        }
    }

    fun replacePlaybackManifest(
        manifest: PlaybackManifest,
        logicalChapters: List<AudioFile>,
        chapterIndex: Int,
        position: Float,
    ) {
        if (!enThread { replacePlaybackManifest(manifest, logicalChapters, chapterIndex, position) }) {
            flushAndIncludeCurrent(true)
            activeManifest = manifest
            mTrackList.addAll(logicalChapters)
            val headerSets = manifest.assets.map { it.requestHeaders }.distinct()
            require(headerSets.size <= 1) { "A manifest cannot mix authenticated and public assets" }
            val authenticatedAsset = manifest.assets.firstOrNull { it.requestHeaders.isNotEmpty() }
            manifestHeaderOrigin = authenticatedAsset?.uri
            manifestRequestHeaders = authenticatedAsset?.requestHeaders.orEmpty()
            val mediaItems = manifest.assets.map { asset ->
                MediaItem.Builder()
                    .setUri(asset.uri)
                    .setMediaId(asset.id)
                    .setMimeType(asset.mimeType)
                    .build()
            }
            mPlayer.player.setMediaItems(mediaItems)
            val logicalIndex = chapterIndex.coerceIn(0, logicalChapters.lastIndex)
            val logical = manifest.chapters.getOrNull(logicalIndex) ?: manifest.chapters.first()
            val global = (logical.startSeconds + position).coerceIn(0.0, manifest.durationSeconds)
            val (assetIndex, assetPosition) = manifest.globalToAsset(global)
            mPlayer.play = logicalChapters[logicalIndex]
            mCachedMediaItemIndex = assetIndex
            mCachedPositionMs = (assetPosition * 1000).toLong()
            mPlayer.player.prepare()
            mPlayer.player.seekTo(assetIndex, (assetPosition * 1000).toLong())
        }
    }

    override fun addAudioAsset(play: AudioFile) {
        addAudioAssets(listOf(play))
    }

    override fun addAudioAssets(play: List<AudioFile>) {
        if (!enThread { addAudioAssets(play) }) {
            activeManifest = null
            manifestHeaderOrigin = null
            manifestRequestHeaders = emptyMap()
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
            
            if (mPlayer.player.hasNextMediaItem()) {
                // Keep the logical chapter pointer in sync even if equality or an
                // external queue mutation made the normal index lookup fail.
                val nextPath = mPlayer.player.getMediaItemAt(mPlayer.player.currentMediaItemIndex + 1).mediaId
                mTrackList.firstOrNull { it.path == nextPath }?.let { mPlayer.play = it }
                mPlayer.player.seekToNextMediaItem()
            }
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
            activeManifest?.let { manifest ->
                val chapter = manifest.chapters.getOrNull(fileIndex) ?: return
                val (assetIndex, assetPosition) = manifest.globalToAsset(chapter.startSeconds)
                mCachedMediaItemIndex = assetIndex
                mCachedPositionMs = (assetPosition * 1000).toLong()
                mPlayer.player.seekTo(assetIndex, (assetPosition * 1000).toLong())
                return
            }
            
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

            activeManifest?.let { manifest ->
                val chapter = manifest.chapters.getOrNull(currentFile.index) ?: return
                val global = (chapter.startSeconds + seconds).coerceIn(chapter.startSeconds, chapter.endSeconds)
                val (assetIndex, assetPosition) = manifest.globalToAsset(global)
                mCachedMediaItemIndex = assetIndex
                mCachedPositionMs = (assetPosition * 1000).toLong()
                mPlayer.player.seekTo(assetIndex, (assetPosition * 1000).toLong())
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

    private fun reportManifestProgress(manifest: PlaybackManifest) {
        val asset = manifest.assets.getOrNull(mPlayer.player.currentMediaItemIndex) ?: return
        val globalSeconds = (asset.startSeconds + mCachedPositionMs / 1000.0)
            .coerceIn(0.0, manifest.durationSeconds)
        val chapter = manifest.chapterFor(globalSeconds)
        val logicalFile = mTrackList.getOrNull(chapter.index) ?: return
        val previous = mPlayer.play
        if (previous !== logicalFile) {
            previous?.let { finished ->
                val previousChapter = manifest.chapters.getOrNull(finished.index)
                if (previousChapter != null && globalSeconds >= previousChapter.endSeconds && !mPlayer.bFinishHasBeenReported) {
                    mCallbackHandler.post {
                        mEventListener?.onPlayItemFinishedPlayback(finished, MixingAudioPlayer.PLAY_COMPLETION_REACHED_END, null)
                    }
                }
            }
            mPlayer.play = logicalFile
        }
        if (!mPlayer.bStartHasBeenReported) {
            mPlayer.bStartHasBeenReported = true
            mCallbackHandler.post { mEventListener?.onPlayItemBeganPlayback(logicalFile) }
        }
        val relative = (globalSeconds - chapter.startSeconds).coerceIn(0.0, chapter.endSeconds - chapter.startSeconds).toFloat()
        val duration = (chapter.endSeconds - chapter.startSeconds).toFloat()
        mCallbackHandler.post { mEventListener?.onProgressUpdate(logicalFile, relative, duration) }
    }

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
        private const val DEFAULT_MINIMUM_SILENCE_DURATION_SECONDS = 2
        private const val MICROS_PER_SECOND = 1_000_000L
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

/**
 * A Media3 audio processor chain whose silence duration can change while the
 * player is running. Changing the duration is applied at Media3's next drained
 * audio-pipeline boundary, so playback and the active MediaSession stay intact.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private class ConfigurableSilenceSkippingAudioProcessorChain(
    initialMinimumSilenceDurationUs: Long,
) : AudioProcessorChain {

    private val silenceProcessor = ConfigurableSilenceSkippingAudioProcessor(
        initialMinimumSilenceDurationUs
    )
    private val sonicProcessor = SonicAudioProcessor()
    private val processors = arrayOf<AudioProcessor>(silenceProcessor, sonicProcessor)

    fun setMinimumSilenceDurationUs(minimumSilenceDurationUs: Long) {
        silenceProcessor.setMinimumSilenceDurationUs(minimumSilenceDurationUs)
    }

    override fun getAudioProcessors(): Array<AudioProcessor> = processors

    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
        sonicProcessor.setSpeed(playbackParameters.speed)
        sonicProcessor.setPitch(playbackParameters.pitch)
        return playbackParameters
    }

    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean {
        silenceProcessor.setEnabled(skipSilenceEnabled)
        return skipSilenceEnabled
    }

    override fun getMediaDuration(playoutDuration: Long): Long =
        if (sonicProcessor.isActive) sonicProcessor.getMediaDuration(playoutDuration) else playoutDuration

    override fun getSkippedOutputFrameCount(): Long = silenceProcessor.skippedFrames
}

/**
 * Delegates to Media3's processor while swapping in a fresh instance only once
 * the audio sink has drained the old one. Media3 requires that boundary before
 * changing silence-processing parameters.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private class ConfigurableSilenceSkippingAudioProcessor(
    initialMinimumSilenceDurationUs: Long,
) : AudioProcessor {

    private var requestedMinimumSilenceDurationUs = initialMinimumSilenceDurationUs
    private var appliedMinimumSilenceDurationUs = initialMinimumSilenceDurationUs
    private var inputFormat: AudioProcessor.AudioFormat? = null
    private var delegate = createProcessor(initialMinimumSilenceDurationUs)

    val skippedFrames: Long
        get() = delegate.skippedFrames

    fun setMinimumSilenceDurationUs(minimumSilenceDurationUs: Long) {
        requestedMinimumSilenceDurationUs = minimumSilenceDurationUs
    }

    fun setEnabled(enabled: Boolean) {
        if (requestedMinimumSilenceDurationUs != appliedMinimumSilenceDurationUs) {
            delegate.reset()
            delegate = createProcessor(requestedMinimumSilenceDurationUs)
            inputFormat?.let { delegate.configure(it) }
            appliedMinimumSilenceDurationUs = requestedMinimumSilenceDurationUs
        }
        delegate.setEnabled(enabled)
    }

    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        inputFormat = inputAudioFormat
        return delegate.configure(inputAudioFormat)
    }

    override fun isActive(): Boolean = delegate.isActive

    override fun queueInput(inputBuffer: ByteBuffer) {
        delegate.queueInput(inputBuffer)
    }

    override fun queueEndOfStream() {
        delegate.queueEndOfStream()
    }

    override fun getOutput(): ByteBuffer = delegate.output

    override fun isEnded(): Boolean = delegate.isEnded

    @Suppress("DEPRECATION")
    override fun flush() {
        delegate.flush()
    }

    override fun flush(streamMetadata: AudioProcessor.StreamMetadata) {
        delegate.flush(streamMetadata)
    }

    override fun reset() {
        inputFormat = null
        delegate.reset()
    }

    private fun createProcessor(minimumSilenceDurationUs: Long) = SilenceSkippingAudioProcessor(
        minimumSilenceDurationUs,
        SilenceSkippingAudioProcessor.DEFAULT_SILENCE_RETENTION_RATIO,
        SilenceSkippingAudioProcessor.DEFAULT_MAX_SILENCE_TO_KEEP_DURATION_US,
        SilenceSkippingAudioProcessor.DEFAULT_MIN_VOLUME_TO_KEEP_PERCENTAGE,
        SilenceSkippingAudioProcessor.DEFAULT_SILENCE_THRESHOLD_LEVEL,
    )
}

@androidx.annotation.OptIn(UnstableApi::class)
private class SilenceSkippingRenderersFactory(
    context: Context,
    private val audioProcessorChain: AudioProcessorChain,
) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParameters: Boolean,
    ): AudioSink = DefaultAudioSink.Builder(context)
        .setAudioProcessorChain(audioProcessorChain)
        .setEnableFloatOutput(enableFloatOutput)
        .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParameters)
        .build()
}

internal fun audiobookshelfHeadersForUri(
    requestUrl: String,
    allowedOriginUrl: String?,
    headers: Map<String, String>,
): Map<String, String> {
    if (allowedOriginUrl == null || headers.isEmpty()) return emptyMap()
    val request = runCatching { URI(requestUrl) }.getOrNull() ?: return emptyMap()
    val allowed = runCatching { URI(allowedOriginUrl) }.getOrNull() ?: return emptyMap()
    fun effectivePort(uri: URI): Int = when {
        uri.port >= 0 -> uri.port
        uri.scheme.equals("https", true) -> 443
        uri.scheme.equals("http", true) -> 80
        else -> -1
    }
    return if (
        request.scheme.equals(allowed.scheme, true) &&
        request.host.equals(allowed.host, true) &&
        effectivePort(request) == effectivePort(allowed)
    ) headers else emptyMap()
}
