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
    castContext: CastContext,
    mainLooper: Looper
) : MixingAudioPlayer, Player.Listener {

    companion object {
        private const val TAG = "CastMixingPlayer"
    }

    private val castPlayer = CastPlayer(castContext)
    private val mainHandler = Handler(mainLooper)
    
    override var volume: Float
        get() = castPlayer.volume
        set(value) { castPlayer.volume = value }

    override var state: State = State.READY_TO_PLAY
    
    // targetPosition stores the RELATIVE chapter seconds we expect to be at
    private var targetPosition: Float? = null

    override val currentPlayTime: Float
        get() {
            val pos = castPlayer.currentPosition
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
        get() = mTrackList.getOrNull(castPlayer.currentMediaItemIndex)
        
    override val currentPlayDuration: Float
        get() = currentPlay?.durationinSecs ?: 0f
        
    override var playbackRate: Float
        get() = castPlayer.playbackParameters.speed
        set(value) { castPlayer.setPlaybackSpeed(value) }

    override var mEventListener: MixingAudioPlayer.EventListener? = null
    
    private val mTrackList = mutableListOf<AudioFile>()
    private var isPlayingReported = false

    init {
        castPlayer.addListener(this)
        startProgressUpdates()
    }

    override fun seekToFile(fileIndex: Int) {
        Log.d(TAG, "Seeking to file index: $fileIndex")
        if (fileIndex in 0 until mTrackList.size) {
            val nextFile = mTrackList[fileIndex]
            targetPosition = 0f
            castPlayer.seekTo(fileIndex, nextFile.startTimeMs)
        }
    }

    override fun addAudioAsset(play: AudioFile) {
        mTrackList.add(play)
        castPlayer.addMediaItem(convertToMediaItem(play))
        castPlayer.prepare()
    }

    override fun addAudioAssets(play: List<AudioFile>) {
        mTrackList.addAll(play)
        castPlayer.addMediaItems(play.map { convertToMediaItem(it) })
        castPlayer.prepare()
    }

    fun setMediaItems(play: List<AudioFile>, startIndex: Int, positionMs: Long) {
        Log.d(TAG, "setMediaItems: size=${play.size}, startIdx=$startIndex, pos=$positionMs")
        mTrackList.clear()
        mTrackList.addAll(play)
        
        val current = play.getOrNull(startIndex)
        val absolutePos = (current?.startTimeMs ?: 0L) + positionMs
        targetPosition = positionMs / 1000f
        
        castPlayer.setMediaItems(play.map { convertToMediaItem(it) }, startIndex, absolutePos)
        castPlayer.prepare()
    }

    override fun play() {
        castPlayer.play()
    }

    override fun pause() {
        castPlayer.pause()
    }

    override fun skip() {
        castPlayer.seekToNext()
    }

    override fun seekTo(seconds: Float) {
        targetPosition = seconds
        val current = currentPlay
        val absoluteMs = (seconds * 1000).toLong() + (current?.startTimeMs ?: 0L)
        castPlayer.seekTo(absoluteMs)
    }

    override fun flush() {
        mTrackList.clear()
        castPlayer.clearMediaItems()
        targetPosition = null
    }

    override fun flushAndIncludeCurrent(bTrue: Boolean) {
        flush()
    }

    override fun destroy() {
        castPlayer.removeListener(this)
        castPlayer.release()
    }

    private fun convertToMediaItem(audioFile: AudioFile): MediaItem {
        val castUrl = PlayerInstance.mediaCastServer?.getFileUrl(audioFile.path, audioFile.index) ?: ""
        val artUrl = PlayerInstance.mediaCastServer?.getArtUrl(audioFile.audioBookId) ?: ""
        val mimeType = getMimeType(audioFile.path)
        
        Log.d(TAG, "Converting ${audioFile.name} -> URL=$castUrl")

        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(audioFile.album ?: audioFile.name) 
            .setArtist(audioFile.artist ?: "Unknown Author") 
            .setAlbumTitle(audioFile.album)
            .setAlbumArtist(audioFile.artist)
            .setSubtitle(audioFile.name) 
            .setArtworkUri(Uri.parse(artUrl))
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

        audioFile.cover?.let {
            if (it.isNotEmpty()) {
                metadataBuilder.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
        }
            
        return MediaItem.Builder()
            .setMediaId(audioFile.id.toString())
            .setUri(Uri.parse(castUrl))
            .setMimeType(mimeType)
            .setMediaMetadata(metadataBuilder.build())
            .build()
    }

    private fun getMimeType(path: String): String {
        return when {
            path.endsWith(".mp3", true) -> "audio/mpeg"
            path.endsWith(".m4a", true) || path.endsWith(".m4b", true) -> "audio/mp4"
            path.endsWith(".wav", true) -> "audio/wav"
            else -> "audio/*"
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val newState = when (playbackState) {
            Player.STATE_READY -> {
                val current = currentPlay
                if (current != null && castPlayer.currentPosition >= current.startTimeMs) {
                    targetPosition = null
                }
                if (castPlayer.playWhenReady) State.PLAYING else State.READY_TO_PLAY
            }
            Player.STATE_BUFFERING -> State.STALLED
            Player.STATE_ENDED -> State.COMPLETED
            else -> State.READY_TO_PLAY
        }
        if (newState != state) {
            state = newState
            mEventListener?.onPlayerStateChanged(state)
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) {
            state = State.PLAYING
            if (!isPlayingReported) {
                currentPlay?.let { mEventListener?.onPlayItemBeganPlayback(it) }
                isPlayingReported = true
            }
        } else {
            state = if (castPlayer.playbackState == Player.STATE_ENDED) State.COMPLETED else State.READY_TO_PLAY
        }
        mEventListener?.onPlayerStateChanged(state)
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        isPlayingReported = false
        val current = currentPlay
        if (current != null) {
            targetPosition = 0f
            if (castPlayer.currentPosition < current.startTimeMs) {
                Log.d(TAG, "Transitioned to ${current.name}, performing absolute seek to ${current.startTimeMs}")
                castPlayer.seekTo(current.startTimeMs)
            }
            
            mEventListener?.onPlayItemReadyForPlayback(current)
            if (castPlayer.isPlaying) {
                mEventListener?.onPlayItemBeganPlayback(current)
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
                val current = currentPlay
                if (current != null && (state == State.PLAYING || state == State.STALLED)) {
                    val rawPos = castPlayer.currentPosition
                    val relativePos = (rawPos - current.startTimeMs) / 1000f
                    val duration = current.durationinSecs
                    
                    // Check for Chapter Overflow (Virtual End of Chapter)
                    if (relativePos >= duration - 0.1f) {
                        Log.d(TAG, "Chapter '${current.name}' finished (overflow detected).")
                        
                        // Stop reporting progress for this item
                        mEventListener?.onProgressUpdate(current, duration, duration)
                        
                        // Force transition to next chapter if available
                        if (castPlayer.hasNextMediaItem()) {
                            Log.d(TAG, "Transitioning to next media item automatically.")
                            castPlayer.seekToNext()
                        } else {
                            Log.d(TAG, "No more chapters, marking as completed.")
                            state = State.COMPLETED
                            mEventListener?.onPlayerStateChanged(state)
                            mEventListener?.onPlayItemFinishedPlayback(current, MixingAudioPlayer.PLAY_COMPLETION_REACHED_END, null)
                        }
                    } else {
                        mEventListener?.onProgressUpdate(current, currentPlayTime, duration)
                    }
                }
                mainHandler.postDelayed(this, 500)
            }
        })
    }
}
