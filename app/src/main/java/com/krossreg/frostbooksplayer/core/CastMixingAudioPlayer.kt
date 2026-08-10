package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.DefaultMediaItemConverter
import androidx.media3.cast.MediaItemConverter
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.MediaQueueItem
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.core.cast.MediaCastServer
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.MixingAudioPlayer
import com.krossreg.frostbooksplayer.core.objects.State

@OptIn(UnstableApi::class)
class CastMixingAudioPlayer(
    private val context: Context,
    private val castContext: CastContext,
    private val playerLooper: Looper
) : MixingAudioPlayer, Player.Listener {

    companion object {
        private const val TAG = "CastMixingPlayer"
        private const val HLS_MIME_TYPE = "application/vnd.apple.mpegurl"
        private const val SERVER_READY_MAX_ATTEMPTS = 20
        private const val SERVER_READY_RETRY_DELAY_MS = 150L
    }

    private lateinit var castPlayer: CastPlayer
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackHandler = mainHandler
    
    @Volatile private var mCachedPositionMs: Long = 0
    @Volatile private var mCachedDurationMs: Long = 0
    @Volatile private var mCachedVolume: Float = 1f
    @Volatile private var mCachedSpeed: Float = 1f
    @Volatile private var mCachedCurrentIndex: Int = 0
    // Absolute source-file position represented by position zero in the current
    // Cast item. Direct files use zero; an offset-anchored HLS playlist uses the
    // requested M4B position. This keeps the phone UI on the original chapter
    // timeline even though the receiver sees every HLS reload start at 00:00.
    @Volatile private var remoteTimelineOriginMs: Long = 0L
    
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
    @Volatile private var playWhenReadyRequested = false
    /**
     * Preserve the user's play intent across an abrupt Cast-session shutdown.
     * CastPlayer can report READY/idle while the session is tearing down, so its
     * final [state] alone is not sufficient to decide whether local playback
     * should resume.
     */
    internal val shouldResumeAfterDisconnect: Boolean
        get() = playWhenReadyRequested && state != State.COMPLETED
    private var mediaRequestGeneration = 0
    // Both the 500 ms progress poll and Cast's STATE_ENDED callback can observe
    // EOF. Remember which LOAD generation was advanced so a close race cannot
    // skip two logical chapters.
    private var advancedMediaRequestGeneration = -1
    private var lastFinishedChapterIndex = -1
    private var remoteFailureReported = false
    // Use a rolling receiver queue. Loading the whole book delays Google Home
    // startup, while loading only one HLS item makes chapter advancement depend on
    // a STATE_ENDED callback that some receivers omit. Start with two items and
    // append one more after each native transition.
    private var loadedPath: String? = null
    // AudioBookPlayer normally calls seekToFile(index) immediately followed by
    // seekTo(position). Defer the zero-position file selection by one main-loop
    // turn so those two calls become one HLS LOAD at the actual requested offset.
    private var deferredFileSelection: Runnable? = null

    /**
     * Cast's receiver assumes MPEG-TS for HLS unless the sender explicitly marks
     * packed AAC segments. MIME type and the .aac extension alone are not enough
     * for the Default Media Receiver.
     */
    private class PackedAacHlsMediaItemConverter : MediaItemConverter {
        private val delegate = DefaultMediaItemConverter()

        override fun toMediaQueueItem(mediaItem: MediaItem): MediaQueueItem {
            return delegate.toMediaQueueItem(mediaItem).also { queueItem ->
                if (mediaItem.localConfiguration?.mimeType == HLS_MIME_TYPE) {
                    queueItem.media?.writer?.setHlsSegmentFormat(HlsSegmentFormat.AAC)
                }
            }
        }

        override fun toMediaItem(mediaQueueItem: MediaQueueItem): MediaItem =
            delegate.toMediaItem(mediaQueueItem)
    }

    /** Invoked when the receiver cannot obtain the phone-hosted media stream. */
    var onConnectionLost: (() -> Unit)? = null

    init {
        val constructAction = {
            castPlayer = CastPlayer(castContext, PackedAacHlsMediaItemConverter())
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
                mCachedCurrentIndex = fileIndex
                targetPosition = 0f
                deferredFileSelection?.let(mainHandler::removeCallbacks)
                val selection = Runnable {
                    deferredFileSelection = null
                    selectChapter(fileIndex, 0f)
                }
                deferredFileSelection = selection
                mainHandler.post(selection)
            }
        }
    }

    override fun addAudioAsset(play: AudioFile) {
        mainHandler.post {
            mTrackList.add(play)
        }
    }

    override fun addAudioAssets(play: List<AudioFile>) {
        mainHandler.post {
            mTrackList.addAll(play)
        }
    }

    fun setMediaItems(play: List<AudioFile>, startIndex: Int, positionMs: Long) {
        mainHandler.post {
            Log.d(TAG, "setMediaItems: size=${play.size}, startIdx=$startIndex, pos=$positionMs")
            mTrackList.clear()
            mTrackList.addAll(play)
            lastFinishedChapterIndex = startIndex - 1
            deferredFileSelection?.let(mainHandler::removeCallbacks)
            deferredFileSelection = null
            loadedPath = null
            remoteTimelineOriginMs = 0L
            remoteFailureReported = false
            if (play.isEmpty()) {
                mediaRequestGeneration++
                castPlayer.clearMediaItems()
                state = State.READY_TO_PLAY
                return@post
            }
            selectChapter(startIndex, positionMs / 1000f)
        }
    }

    override fun play() {
        mainHandler.post {
            playWhenReadyRequested = true
            castPlayer.play()
        }
    }

    override fun pause() {
        mainHandler.post {
            playWhenReadyRequested = false
            castPlayer.pause()
        }
    }

    override fun skip() {
        mainHandler.post {
            val nextIndex = mCachedCurrentIndex + 1
            if (nextIndex in mTrackList.indices) selectChapter(nextIndex, 0f)
        }
    }

    override fun seekTo(seconds: Float) {
        mainHandler.post {
            // Cancels the zero-position load queued by seekToFile(). The chapter
            // index was updated immediately, so this selects the same chapter at
            // the actual requested position.
            deferredFileSelection?.let(mainHandler::removeCallbacks)
            deferredFileSelection = null
            targetPosition = seconds
            val current = currentPlay
            if (current != null && usesHls(current)) {
                // HLS has a fresh timeline for every chapter/seek; reload a short
                // playlist at the requested offset instead of making the receiver
                // scan a huge M4B's byte ranges.
                selectChapter(mCachedCurrentIndex, seconds)
                return@post
            }
            val absoluteMs = (seconds * 1000).toLong() + (current?.startTimeMs ?: 0L)
            castPlayer.seekTo(absoluteMs)
        }
    }

    override fun flush() {
        mainHandler.post {
            mediaRequestGeneration++
            deferredFileSelection?.let(mainHandler::removeCallbacks)
            deferredFileSelection = null
            mTrackList.clear()
            lastFinishedChapterIndex = -1
            castPlayer.clearMediaItems()
            targetPosition = null
            loadedPath = null
            remoteTimelineOriginMs = 0L
        }
    }

    override fun flushAndIncludeCurrent(bTrue: Boolean) {
        flush()
    }

    override fun destroy() {
        mainHandler.post {
            mediaRequestGeneration++
            deferredFileSelection?.let(mainHandler::removeCallbacks)
            deferredFileSelection = null
            castPlayer.removeListener(this)
            castPlayer.release()
        }
    }

    /**
     * Wait asynchronously for [MediaCastServer] to bind. Starting the Android
     * service is asynchronous, so building a playlist immediately used to put a
     * content:// URI into the Cast queue. That URI is only readable by this app and
     * makes a Google Home remain in BUFFERING forever after local playback pauses.
     */
    private fun loadChapterWhenServerReady(
        file: AudioFile,
        chapterIndex: Int,
        relativePositionSec: Float,
        requestGeneration: Int,
        attempt: Int
    ) {
        if (requestGeneration != mediaRequestGeneration) return

        val server = PlayerInstance.mediaCastServer?.takeIf { it.isReady() }
        val mediaItem = server?.let { buildMediaItem(file, relativePositionSec, it) }

        if (mediaItem == null) {
            if (attempt == 0) PlayerInstance.startService()
            if (playWhenReadyRequested && state != State.STALLED) {
                state = State.STALLED
                callbackHandler.post { mEventListener?.onPlayerStateChanged(state) }
            }
            if (attempt < SERVER_READY_MAX_ATTEMPTS) {
                mainHandler.postDelayed(
                    { loadChapterWhenServerReady(file, chapterIndex, relativePositionSec, requestGeneration, attempt + 1) },
                    SERVER_READY_RETRY_DELAY_MS
                )
            } else {
                reportRemoteFailure(file, IllegalStateException("Cast media server did not become reachable"))
            }
            return
        }

        val absolutePos = file.startTimeMs + (relativePositionSec * 1000).toLong()
        mCachedCurrentIndex = chapterIndex
        mCachedPositionMs = absolutePos
        remoteTimelineOriginMs = if (usesHls(file)) absolutePos else 0L
        loadedPath = file.path
        // An HLS playlist starts at the requested chapter offset. Direct files
        // retain the source's absolute M4B timeline for normal range seeking.
        val queue = mutableListOf(mediaItem)
        mTrackList.getOrNull(chapterIndex + 1)?.let { next ->
            buildMediaItem(next, 0f, server)?.let(queue::add)
        }
        Log.d(
            TAG,
            "Loading rolling Cast queue: chapter=$chapterIndex items=${queue.size} " +
                "generation=$requestGeneration"
        )
        castPlayer.setMediaItems(queue, 0, if (usesHls(file)) 0L else absolutePos)
        castPlayer.prepare()
        if (playWhenReadyRequested) {
            castPlayer.play()
        } else {
            // CastPlayer can retain playWhenReady=true from a Play Services saved-session
            // resume. Preparing a replacement queue must explicitly preserve pause.
            castPlayer.pause()
        }
    }

    private fun selectChapter(chapterIndex: Int, relativePositionSec: Float) {
        deferredFileSelection?.let(mainHandler::removeCallbacks)
        deferredFileSelection = null
        val file = mTrackList.getOrNull(chapterIndex) ?: return
        if (chapterIndex <= lastFinishedChapterIndex && relativePositionSec < file.durationinSecs) {
            lastFinishedChapterIndex = chapterIndex - 1
        }
        val chapterDuration = file.durationinSecs
        val relative = if (chapterDuration.isFinite() && chapterDuration > 0f) {
            relativePositionSec.coerceIn(0f, chapterDuration)
        } else {
            relativePositionSec.coerceAtLeast(0f)
        }
        val absolutePositionMs = file.startTimeMs + (relative * 1000).toLong()
        mCachedCurrentIndex = chapterIndex
        mCachedPositionMs = absolutePositionMs
        targetPosition = relative
        isPlayingReported = false
        val requestGeneration = ++mediaRequestGeneration
        Log.d(
            TAG,
            "Selecting chapter=$chapterIndex relative=${"%.2f".format(relative)}s " +
                "source=${absolutePositionMs}ms hls=${usesHls(file)} generation=$requestGeneration"
        )

        // Adjacent logical chapters in an M4B share the same served file, so seek
        // in place rather than asking the Cast receiver to load another item.
        if (!usesHls(file) && loadedPath == file.path && castPlayer.mediaItemCount > 0) {
            mCachedPositionMs = absolutePositionMs
            castPlayer.seekTo(absolutePositionMs)
            if (playWhenReadyRequested) castPlayer.play() else castPlayer.pause()
            callbackHandler.post {
                mEventListener?.onPlayItemReadyForPlayback(file)
                if (castPlayer.isPlaying) {
                    mEventListener?.onPlayItemBeganPlayback(file)
                    isPlayingReported = true
                }
            }
            return
        }

        loadChapterWhenServerReady(file, chapterIndex, relative, requestGeneration, 0)
    }

    private fun buildMediaItem(file: AudioFile, relativePositionSec: Float, server: MediaCastServer): MediaItem? {
        val httpUrl = if (usesHls(file)) {
            val start = file.startTimeMs + (relativePositionSec * 1000).toLong()
            val remaining = (file.durationinSecs * 1000).toLong() - (relativePositionSec * 1000).toLong()
            server.getHlsUrl(file.path, start, remaining)
        } else server.getFileUrl(file.path, file.index)
        if (httpUrl.isEmpty()) return null
        return convertToMediaItem(file, httpUrl, server.getArtUrl(file.audioBookId), usesHls(file))
    }

    /** Keep one chapter queued ahead without making initial Cast startup scale
     * with the number of chapters in the audiobook. */
    private fun appendChapterAfter(chapterIndex: Int) {
        val nextIndex = chapterIndex + 1
        val next = mTrackList.getOrNull(nextIndex) ?: return
        val alreadyQueued = (0 until castPlayer.mediaItemCount).any { queueIndex ->
            castPlayer.getMediaItemAt(queueIndex).mediaId == next.id.toString()
        }
        if (alreadyQueued) return

        val server = PlayerInstance.mediaCastServer?.takeIf { it.isReady() }
        if (server == null) {
            Log.w(TAG, "Cannot prequeue chapter=$nextIndex: media server is unavailable")
            return
        }
        val item = buildMediaItem(next, 0f, server) ?: run {
            Log.w(TAG, "Cannot prequeue chapter=$nextIndex: no playable URL")
            return
        }
        castPlayer.addMediaItem(item)
        Log.d(TAG, "Appended chapter=$nextIndex to rolling Cast queue")
    }

    private fun convertToMediaItem(file: AudioFile, httpUrl: String, artUrl: String, hls: Boolean): MediaItem {
        // The Chromecast is a separate device on the LAN and cannot read the
        // phone's local content:// / file URIs, so stream each chapter's physical
        // file over the embedded HTTP server — exactly as SonosMixingAudioPlayer
        // does. Without this the receiver enters "casting mode" but can never load
        // the media, so audio stays on the phone.
        val artUri = artUrl.takeIf { it.isNotEmpty() }

        val metadata = MediaMetadata.Builder()
            .setTitle(file.name)
            .setArtist(file.artist)
            .setAlbumTitle(file.album)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .apply { artUri?.let { setArtworkUri(Uri.parse(it)) } }
            .build()

        return MediaItem.Builder()
            .setUri(Uri.parse(httpUrl))
            .setMediaId(file.id.toString())
            .setMimeType(if (hls) HLS_MIME_TYPE else mimeTypeFor(file.path))
            .setMediaMetadata(metadata)
            .build()
    }

    private fun reportRemoteFailure(file: AudioFile?, error: Exception) {
        if (remoteFailureReported) return
        remoteFailureReported = true
        mediaRequestGeneration++
        Log.e(TAG, "Cast hand-off failed", error)
        state = State.STALLED
        callbackHandler.post {
            file?.let { mEventListener?.onPlayFailedToPrepare(it, error) }
            mEventListener?.onPlayerStateChanged(state)
            onConnectionLost?.invoke()
        }
    }

    /** MIME the receiver should use, matching the extension [MediaCastServer]
     *  encodes into the served URL. */
    private fun mimeTypeFor(path: String): String = when {
        path.endsWith(".mp3", true) -> "audio/mpeg"
        else -> "audio/mp4" // .m4b / .m4a / .mp4 and content URIs without an extension
    }

    private fun usesHls(file: AudioFile): Boolean = file.path.substringBefore('?').endsWith(".m4b", true)

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED && playWhenReadyRequested) {
            advanceChapterAtRemoteEnd("STATE_ENDED")
            return
        }
        val newState = when (playbackState) {
            Player.STATE_BUFFERING -> State.STALLED
            Player.STATE_READY -> if (castPlayer.isPlaying && playWhenReadyRequested) {
                State.PLAYING
            } else {
                State.PAUSED
            }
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
        if (isPlaying && !playWhenReadyRequested) {
            // Configuration changes can make Play Services resume a saved receiver
            // session independently of the app. Never turn that callback into user
            // play intent; immediately restore the requested paused state instead.
            Log.w(TAG, "Ignoring unexpected Cast playback while pause is requested")
            castPlayer.pause()
            state = State.PAUSED
            callbackHandler.post { mEventListener?.onPlayerStateChanged(State.PAUSED) }
            return
        }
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
            state = if (castPlayer.playbackState == Player.STATE_ENDED) State.COMPLETED else State.PAUSED
        }
        callbackHandler.post {
            mEventListener?.onPlayerStateChanged(state)
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        isPlayingReported = false
        val previousIndex = mCachedCurrentIndex
        val transitionedIndex = mediaItem?.mediaId?.let { id ->
            mTrackList.indexOfFirst { it.id.toString() == id }
        } ?: -1
        if (transitionedIndex >= 0 && transitionedIndex != previousIndex) {
            reportChapterFinished(previousIndex)

            val transitioned = mTrackList[transitionedIndex]
            mCachedCurrentIndex = transitionedIndex
            mCachedPositionMs = transitioned.startTimeMs
            remoteTimelineOriginMs = if (usesHls(transitioned)) transitioned.startTimeMs else 0L
            targetPosition = null
            loadedPath = transitioned.path
            Log.d(
                TAG,
                "Native Cast transition: chapter=$previousIndex -> $transitionedIndex reason=$reason"
            )
            appendChapterAfter(transitionedIndex)
        }
        val current = currentPlay
        if (current != null) {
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
        if (current != null && (usesHls(current) || newPosition.positionMs >= current.startTimeMs)) {
            targetPosition = null
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        Log.e(TAG, "CastPlayer ERROR [${error.errorCodeName}]: ${error.message}", error)
        reportRemoteFailure(currentPlay, error)
    }

    /** Advance the single-item receiver queue to the next logical chapter. */
    private fun advanceChapterAtRemoteEnd(source: String) {
        // Detached (switchBackFromCast nulls the listener): this player is no
        // longer the active one, so a late STATE_ENDED must not load another
        // chapter — that could even call PlayerInstance.startService() from the
        // background, which crashes on O+.
        if (mEventListener == null) return
        val generation = mediaRequestGeneration
        if (advancedMediaRequestGeneration == generation) {
            Log.d(TAG, "Ignoring duplicate chapter end from $source for generation=$generation")
            return
        }
        val finished = currentPlay ?: return
        advancedMediaRequestGeneration = generation
        val duration = finished.durationinSecs
        mCachedPositionMs = finished.startTimeMs + (duration * 1000).toLong()
        reportChapterFinished(mCachedCurrentIndex)

        val nextIndex = mCachedCurrentIndex + 1
        if (nextIndex in mTrackList.indices) {
            Log.d(
                TAG,
                "Chapter '${finished.name}' ended via $source — advancing to index $nextIndex"
            )
            selectChapter(nextIndex, 0f)
        } else {
            Log.d(TAG, "Last chapter '${finished.name}' ended via $source — completed")
            state = State.COMPLETED
            callbackHandler.post {
                mEventListener?.onPlayerStateChanged(state)
            }
        }
    }

    private fun reportChapterFinished(index: Int) {
        if (index !in mTrackList.indices || index <= lastFinishedChapterIndex) return
        lastFinishedChapterIndex = index
        val finished = mTrackList[index]
        val duration = finished.durationinSecs
        callbackHandler.post {
            mEventListener?.onProgressUpdate(finished, duration, duration)
            mEventListener?.onPlayItemFinishedPlayback(
                finished,
                MixingAudioPlayer.PLAY_COMPLETION_REACHED_END,
                null,
            )
        }
    }

    private fun startProgressUpdates() {
        mainHandler.post(object : Runnable {
            override fun run() {
                if (!::castPlayer.isInitialized) {
                    mainHandler.postDelayed(this, 500)
                    return
                }
                if (::castPlayer.isInitialized) {
                    mCachedVolume = castPlayer.volume
                    mCachedSpeed = castPlayer.playbackParameters.speed
                    
                    val current = currentPlay
                    if (current != null && (state == State.PLAYING || state == State.STALLED)) {
                        mCachedPositionMs = castPlayer.currentPosition + remoteTimelineOriginMs
                        mCachedDurationMs = castPlayer.duration
                        
                        val rawPos = mCachedPositionMs
                        val relativePos = (rawPos - current.startTimeMs) / 1000f
                        val duration = current.durationinSecs
                        
                        // Check for Chapter Overflow (Virtual End of Chapter)
                        if (relativePos >= duration - 0.1f) {
                            Log.d(TAG, "Chapter '${current.name}' finished (overflow detected).")
                            if (usesHls(current)) {
                                // The receiver owns the finite playlist boundary.
                                // Wait for STATE_ENDED instead of replacing the
                                // item here; otherwise the old item's delayed end
                                // callback can arrive after the next LOAD and skip
                                // that new chapter as well.
                                callbackHandler.post {
                                    mEventListener?.onProgressUpdate(current, duration, duration)
                                }
                            } else {
                                advanceChapterAtRemoteEnd("progress overflow")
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
