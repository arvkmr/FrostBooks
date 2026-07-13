package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.cast.CastPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.framework.CastContext
import com.krossreg.frostbooksplayer.PlayerInstance

@OptIn(UnstableApi::class)
class CastMixingAudioPlayer(
    private val context: Context,
    private val castContext: CastContext,
    private val playerLooper: Looper
) : MixingAudioPlayer, Player.Listener {

    companion object {
        private const val TAG = "CastMixingPlayer"
    }

    private lateinit var castPlayer: CastPlayer
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackHandler = mainHandler
    
    @Volatile private var mCachedPositionMs: Long = 0
    @Volatile private var mCachedDurationMs: Long = 0
    @Volatile private var mCachedVolume: Float = 1f
    @Volatile private var mCachedSpeed: Float = 1f
    @Volatile private var mCachedCurrentIndex: Int = 0
    
    override var volume: Float
        get() = mCachedVolume
        set(value) { 
            mCachedVolume = value
            mainHandler.post { castPlayer.volume = value } 
        }

    override var state: State = State.READY_TO_PLAY
    
    // targetPosition stores the RELATIVE chapter seconds we expect to be at
    private var targetPosition: Float? = null

    override val currentPlayTime: Float
        get() {
            if (!::castPlayer.isInitialized) return targetPosition ?: 0f
            val pos = mCachedPositionMs
            val current = currentPlay
            
            // Mask the initial buffering/seeking state to prevent negative jumps in UI
            if (targetPosition != null) {
                if (current != null && pos < current.startTimeMs) return targetPosition!!
                if (current == null && pos <= 0) return targetPosition!!
            }

            return if (current != null) {
                // Return relative time for the phone's UI
                val relative = (pos - current.startTimeMs) / 1000f
                // Clamp to prevent negative time or overflowing past duration
                relative.coerceIn(0f, currentPlayDuration)
            } else {
                (pos / 1000f).coerceAtLeast(0f)
            }
        }
        
    override val currentPlay: AudioFile?
        get() = mTrackList.getOrNull(mCachedCurrentIndex)
        
    override val currentPlayDuration: Float
        get() = currentPlay?.durationinSecs ?: (mCachedDurationMs.toFloat() / 1000f)
        
    override var playbackRate: Float
        get() = mCachedSpeed
        set(value) { 
            mCachedSpeed = value
            mainHandler.post { castPlayer.setPlaybackSpeed(value) } 
        }

    override var mEventListener: MixingAudioPlayer.EventListener? = null
    
    private val mTrackList = java.util.concurrent.CopyOnWriteArrayList<AudioFile>()
    private var isPlayingReported = false

    init {
        val constructAction = {
            castPlayer = CastPlayer(castContext)
            castPlayer.addListener(this)
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            constructAction()
        } else {
            val latch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                constructAction()
                latch.countDown()
            }
            try {
                if (!latch.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    Log.e(TAG, "CastPlayer initialization timed out")
                }
            } catch (e: InterruptedException) {
                Log.e(TAG, "CastPlayer initialization interrupted", e)
            }
        }
        startProgressUpdates()
    }

    override fun seekToFile(fileIndex: Int) {
        mainHandler.post {
            Log.d(TAG, "Seeking to file index: $fileIndex")
            if (fileIndex in 0 until mTrackList.size) {
                val nextFile = mTrackList[fileIndex]
                targetPosition = 0f
                castPlayer.seekTo(fileIndex, nextFile.startTimeMs)
            }
        }
    }

    override fun addAudioAsset(play: AudioFile) {
        mainHandler.post {
            mTrackList.add(play)
            castPlayer.addMediaItem(convertToMediaItem(play))
            castPlayer.prepare()
        }
    }

    override fun addAudioAssets(play: List<AudioFile>) {
        mainHandler.post {
            mTrackList.addAll(play)
            castPlayer.addMediaItems(play.map { convertToMediaItem(it) })
            castPlayer.prepare()
        }
    }

    fun setMediaItems(play: List<AudioFile>, startIndex: Int, positionMs: Long) {
        mainHandler.post {
            Log.d(TAG, "setMediaItems: size=${play.size}, startIdx=$startIndex, pos=$positionMs")
            mTrackList.clear()
            mTrackList.addAll(play)
            
            val current = play.getOrNull(startIndex)
            val absolutePos = (current?.startTimeMs ?: 0L) + positionMs
            targetPosition = positionMs / 1000f
            
            castPlayer.setMediaItems(play.map { convertToMediaItem(it) }, startIndex, absolutePos)
            castPlayer.prepare()
        }
    }

    override fun play() {
        mainHandler.post { castPlayer.play() }
    }

    override fun pause() {
        mainHandler.post { castPlayer.pause() }
    }

    override fun skip() {
        mainHandler.post { castPlayer.seekToNext() }
    }

    override fun seekTo(seconds: Float) {
        mainHandler.post {
            targetPosition = seconds
            val current = currentPlay
            val absoluteMs = (seconds * 1000).toLong() + (current?.startTimeMs ?: 0L)
            castPlayer.seekTo(absoluteMs)
        }
    }

    override fun flush() {
        mainHandler.post {
            mTrackList.clear()
            castPlayer.clearMediaItems()
            targetPosition = null
        }
    }

    override fun flushAndIncludeCurrent(bTrue: Boolean) {
        flush()
    }

    override fun destroy() {
        mainHandler.post {
            castPlayer.removeListener(this)
            castPlayer.release()
        }
    }

    private fun convertToMediaItem(file: AudioFile): MediaItem {
        // The Chromecast is a separate device on the LAN and cannot read the
        // phone's local content:// / file URIs, so stream each chapter's physical
        // file over the embedded HTTP server — exactly as SonosMixingAudioPlayer
        // does. Without this the receiver enters "casting mode" but can never load
        // the media, so audio stays on the phone.
        // Resolve the HTTP URL without blocking — this runs on the CastPlayer's own
        // looper, and stalling it during session setup wedges the hand-off (the
        // receiver never finishes entering cast mode). The LAN server is started in
        // AudioBookPlayer.switchToCastPlayer and is normally already up during
        // playback; if it isn't ready yet we fall back to the local path.
        val server = PlayerInstance.mediaCastServer
        val httpUrl = server?.getFileUrl(file.path, file.index)?.takeIf { it.isNotEmpty() }
        if (httpUrl == null) {
            Log.w(TAG, "Cast media server not ready for ${file.name} — using local path (may not play)")
        }
        val mediaUri = httpUrl ?: file.path
        val artUri = server?.getArtUrl(file.audioBookId)?.takeIf { it.isNotEmpty() }

        val metadata = MediaMetadata.Builder()
            .setTitle(file.name)
            .setArtist(file.artist)
            .setAlbumTitle(file.album)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .apply { artUri?.let { setArtworkUri(Uri.parse(it)) } }
            .build()

        return MediaItem.Builder()
            .setUri(Uri.parse(mediaUri))
            .setMediaId(file.id.toString())
            .setMimeType(mimeTypeFor(file.path))
            .setMediaMetadata(metadata)
            .build()
    }

    /** MIME the receiver should use, matching the extension [MediaCastServer]
     *  encodes into the served URL. */
    private fun mimeTypeFor(path: String): String = when {
        path.endsWith(".mp3", true) -> "audio/mpeg"
        else -> "audio/mp4" // .m4b / .m4a / .mp4 and content URIs without an extension
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val newState = when (playbackState) {
            Player.STATE_BUFFERING -> State.STALLED
            Player.STATE_READY -> if (castPlayer.isPlaying) State.PLAYING else State.READY_TO_PLAY
            Player.STATE_ENDED -> State.COMPLETED
            else -> State.READY_TO_PLAY
        }
        if (newState != state) {
            state = newState
            callbackHandler.post {
                mEventListener?.onPlayerStateChanged(state)
            }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) {
            state = State.PLAYING
            if (!isPlayingReported) {
                currentPlay?.let { file ->
                    callbackHandler.post {
                        mEventListener?.onPlayItemBeganPlayback(file)
                    }
                }
                isPlayingReported = true
            }
        } else {
            state = if (castPlayer.playbackState == Player.STATE_ENDED) State.COMPLETED else State.READY_TO_PLAY
        }
        callbackHandler.post {
            mEventListener?.onPlayerStateChanged(state)
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        isPlayingReported = false
        if (::castPlayer.isInitialized) {
            mCachedCurrentIndex = castPlayer.currentMediaItemIndex
        }
        val current = currentPlay
        if (current != null) {
            targetPosition = 0f
            if (castPlayer.currentPosition < current.startTimeMs) {
                Log.d(TAG, "Transitioned to ${current.name}, performing absolute seek to ${current.startTimeMs}")
                castPlayer.seekTo(current.startTimeMs)
            }
            
            callbackHandler.post {
                mEventListener?.onPlayItemReadyForPlayback(current)
            }
            if (castPlayer.isPlaying) {
                callbackHandler.post {
                    mEventListener?.onPlayItemBeganPlayback(current)
                }
                isPlayingReported = true
            }
        }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int
    ) {
        val current = currentPlay
        if (current != null && newPosition.positionMs >= current.startTimeMs) {
            targetPosition = null
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        Log.e(TAG, "CastPlayer ERROR [${error.errorCodeName}]: ${error.message}", error)
    }

    private fun startProgressUpdates() {
        mainHandler.post(object : Runnable {
            override fun run() {
                if (!::castPlayer.isInitialized) {
                    mainHandler.postDelayed(this, 500)
                    return
                }
                if (::castPlayer.isInitialized) {
                    mCachedCurrentIndex = castPlayer.currentMediaItemIndex
                    mCachedVolume = castPlayer.volume
                    mCachedSpeed = castPlayer.playbackParameters.speed
                    
                    val current = currentPlay
                    if (current != null && (state == State.PLAYING || state == State.STALLED)) {
                        mCachedPositionMs = castPlayer.currentPosition
                        mCachedDurationMs = castPlayer.duration
                        
                        val rawPos = mCachedPositionMs
                        val relativePos = (rawPos - current.startTimeMs) / 1000f
                        val duration = current.durationinSecs
                        
                        // Check for Chapter Overflow (Virtual End of Chapter)
                        if (relativePos >= duration - 0.1f) {
                            Log.d(TAG, "Chapter '${current.name}' finished (overflow detected).")
                            
                            // Stop reporting progress for this item
                            callbackHandler.post {
                                mEventListener?.onProgressUpdate(current, duration, duration)
                            }
                            
                            // Force transition to next chapter if available
                            if (castPlayer.hasNextMediaItem()) {
                                Log.d(TAG, "Transitioning to next media item automatically.")
                                castPlayer.seekToNext()
                            } else {
                                Log.d(TAG, "No more chapters, marking as completed.")
                                state = State.COMPLETED
                                callbackHandler.post {
                                    mEventListener?.onPlayerStateChanged(state)
                                    mEventListener?.onPlayItemFinishedPlayback(current, MixingAudioPlayer.PLAY_COMPLETION_REACHED_END, null)
                                }
                            }
                        } else {
                            callbackHandler.post {
                                mEventListener?.onProgressUpdate(current, currentPlayTime, duration)
                            }
                        }
                    }
                }
                mainHandler.postDelayed(this, 500)
            }
        })
    }
}
