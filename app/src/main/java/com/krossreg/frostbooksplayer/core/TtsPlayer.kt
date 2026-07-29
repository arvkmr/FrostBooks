package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.cast.CastPlayer
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.example.pocket_tts_engine.PocketTtsListener
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import com.krossreg.frostbooksplayer.core.statistics.ActivityTracker
import com.krossreg.frostbooksplayer.core.narration.NeuTtsReaderNarrationEngine
import com.krossreg.frostbooksplayer.core.narration.ReaderNarrationListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.example.pocket_tts_engine.PocketTtsManager
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.ByteArrayOutputStream
import java.io.File

@OptIn(UnstableApi::class)
class TtsPlayer(private val context: Context) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val ttsManager = PocketTtsManager.getInstance(context)
    private val neuTtsReader = NeuTtsReaderNarrationEngine.getInstance(context)
    private val activityTracker = ActivityTracker.get(context)
    private var currentEbook: EbookEntity? = null
    private var mPlayWhenReady = false
    private var narrationRate = 1f
    private var castPlaybackRate = 1f
    private var artworkData: ByteArray? = null
    private val readerNarrationQueue = ReaderNarrationQueue()

    // Byte-offset timeline for Cast playback. Populated as sentences are
    // synthesized; the progress poller uses elapsed realtime (not
    // castPlayer.currentPosition which lags via the Cast protocol) to
    // advance through sentences in lockstep with actual playback.
    private data class SentenceSpan(val text: String, val startByte: Long, val endByte: Long)
    private val timeline = mutableListOf<SentenceSpan>()
    private val timelineLock = Any()
    @Volatile private var timelineTotalBytes: Long = 0
    private var currentTimelineIdx = -1
    private var progressHandler: Handler? = null
    private var progressRunnable: Runnable? = null

    // 24000 samples/sec * 1 channel * 2 bytes/sample / 1000 ms/sec
    private val bytesPerMs = 48L

    // Elapsed-realtime tracking for pause-aware progress.
    private var streamStartRealtimeMs: Long = 0
    private var pausedAtRealtimeMs: Long = 0
    private var totalPausedMs: Long = 0

    private var castPlayer: CastPlayer? = null
    var isCasting = false
        private set

    private var currentMediaItem = MediaItem.Builder()
        .setMediaId("tts_default")
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle("KrossBooks")
                .setArtist("AI Narration")
                .build()
        )
        .build()

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val playerHandler = Handler(Looper.getMainLooper())

    init {
        ttsManager.addListener(object : PocketTtsListener {
            override fun onSentenceStarted(text: String, originalText: String) {}

            override fun onNarrationComplete() {
                dispatchPlayerUpdate {
                    readerNarrationQueue.clear()
                    mPlayWhenReady = false
                    activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_TTS)
                    invalidateState()
                }
            }

            override fun onPlaybackStateChanged(isPlaying: Boolean) {
                dispatchPlayerUpdate {
                    updateActivityTracking(isPlaying)
                    invalidateState()
                }
            }
        })

        neuTtsReader.addListener(object : ReaderNarrationListener {
            override fun onNarrationComplete() {
                dispatchPlayerUpdate {
                    readerNarrationQueue.clear()
                    mPlayWhenReady = false
                    activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_TTS)
                    invalidateState()
                }
            }

            override fun onPlaybackStateChanged(isPlaying: Boolean) {
                dispatchPlayerUpdate {
                    updateActivityTracking(isPlaying)
                    invalidateState()
                }
            }
        })

        // Initialize CastContext asynchronously to avoid main-thread blocking
        ioScope.launch {
            try {
                val castContext = CastContext.getSharedInstance(context)
                withContext(Dispatchers.Main) {
                    castPlayer = CastPlayer(castContext)
                    castPlayer?.addListener(object : Player.Listener {
                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            updateActivityTracking(isPlaying)
                            invalidateState()
                        }
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == Player.STATE_ENDED) {
                                stopProgressPolling()
                                ttsManager.fireNarrationComplete()
                            }
                            invalidateState()
                        }
                        override fun onPositionDiscontinuity(
                            oldPosition: Player.PositionInfo,
                            newPosition: Player.PositionInfo,
                            reason: Int
                        ) {
                            invalidateState()
                        }
                    })

                    castContext.sessionManager.addSessionManagerListener(object : SessionManagerListener<CastSession> {
                        override fun onSessionStarted(session: CastSession, sessionId: String) {
                            isCasting = true
                            ttsManager.stop() // Stop local playback immediately
                            neuTtsReader.stop()
                            currentEbook?.let { updateMediaItem(it) }
                            invalidateState()
                        }
                        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                            isCasting = true
                            ttsManager.stop() // Stop local playback immediately
                            neuTtsReader.stop()
                            currentEbook?.let { updateMediaItem(it) }
                            invalidateState()
                        }
                        override fun onSessionEnded(session: CastSession, error: Int) {
                            isCasting = false
                            activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_TTS)
                            invalidateState()
                        }
                        override fun onSessionStarting(session: CastSession) {}
                        override fun onSessionStartFailed(session: CastSession, error: Int) {}
                        override fun onSessionEnding(session: CastSession) {}
                        override fun onSessionResuming(session: CastSession, sessionId: String) {}
                        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
                        override fun onSessionSuspended(session: CastSession, reason: Int) {}
                    }, CastSession::class.java)
                }
            } catch (e: Exception) {
                // Cast not available
            }
        }
    }

    private fun dispatchPlayerUpdate(update: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) update() else playerHandler.post(update)
    }

    /**
     * If [ebookId] is the ebook currently loaded for narration, stop the TTS player and detach it.
     * Used when an ebook is deleted from the device so narration doesn't keep reading a file that
     * is about to vanish. No-op when a different ebook (or none) is loaded.
     */
    fun stopIfCurrent(ebookId: Int) {
        if (currentEbook?.id != ebookId) return
        stop()
        currentEbook = null
    }

    fun setEbook(ebook: EbookEntity) {
        if (currentEbook?.id == ebook.id && artworkData != null && !isCasting) return

        if (currentEbook?.id != ebook.id) {
            activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_TTS)
            // Never show the previous book's cover while the new cover is loading.
            artworkData = null
        }

        currentEbook = ebook
        // Publish the title/author synchronously. Artwork is added by the async refresh below,
        // but the notification should identify the book as soon as narration is requested.
        updateMediaItem(ebook)
        
        // Resolve artwork asynchronously.
        ioScope.launch {
            val bitmap = ebook.coverPath.let { path ->
                try {
                    val file = File(path)
                    if (file.exists()) {
                        BitmapFactory.decodeFile(path)
                    } else null
                } catch (e: Exception) { null }
            }
            
            val bytes = bitmap?.let {
                val stream = ByteArrayOutputStream()
                it.compress(Bitmap.CompressFormat.PNG, 90, stream)
                stream.toByteArray()
            }
            
            withContext(Dispatchers.Main) {
                artworkData = bytes
                updateMediaItem(ebook)
                // If casting, the receiver needs the ebook art
                bytes?.let { 
                    PlayerInstance.mediaCastServer?.setTtsCoverArt(ebook.id.toLong(), it) 
                }
            }
        }
    }

    /** Starts chapter de-duplication with the same lifetime as the TTS session. */
    fun beginReaderNarration(ebookId: Int, chapterIndices: Iterable<Int>) {
        readerNarrationQueue.begin(ebookId, chapterIndices)
    }

    fun isReaderNarrationFor(ebookId: Int): Boolean =
        readerNarrationQueue.isActiveFor(ebookId)

    /** Claims a newly loaded chapter before the reader hands it to the engine. */
    fun claimReaderNarrationChapter(ebookId: Int, chapterIndex: Int): Boolean =
        readerNarrationQueue.claim(ebookId, chapterIndex)

    fun endReaderNarration(ebookId: Int) {
        readerNarrationQueue.clear(ebookId)
    }

    private fun updateMediaItem(ebook: EbookEntity) {
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(ebook.name)
            .setArtist(ebook.author)
            .setAlbumTitle(ebook.name)
            .setAlbumArtist(ebook.author)
            .setDisplayTitle(ebook.name)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)

        artworkData?.let {
            metadataBuilder.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        
        // For Cast, metadata with URL art is more reliable.
        val artUrl = PlayerInstance.mediaCastServer?.getArtUrl(ebook.id.toLong()) ?: ""
        if (artUrl.isNotBlank()) metadataBuilder.setArtworkUri(Uri.parse(artUrl))

        currentMediaItem = MediaItem.Builder()
            .setMediaId("tts_ebook_${ebook.id}")
            .setMediaMetadata(metadataBuilder.build())
            .build()
            
        invalidateState()
    }

    fun onPlayStarted(effectiveRate: Float = narrationRate) {
        narrationRate = effectiveRate.takeIf { it.isFinite() && it > 0f } ?: 1f
        mPlayWhenReady = true
        updateActivityTracking(
            if (isCasting) castPlayer?.isPlaying == true
            else if (neuTtsReader.isNarrating) neuTtsReader.isPlaying
            else ttsManager.isPlaying(),
        )
        invalidateState()
    }

    override fun getState(): State {
        val cast = castPlayer
        val currentMediaItemData = currentMediaItem.toTtsMediaItemData()

        if (isCasting && cast != null) {
            return State.Builder()
                .setAvailableCommands(
                    Player.Commands.Builder()
                        .addAllCommands()
                        .build()
                )
                .setPlayWhenReady(cast.playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(cast.playbackState)
                .setCurrentMediaItemIndex(0)
                .setPlaylist(listOf(currentMediaItemData))
                .build()
        }

        val playbackState = if (ttsManager.isNarrating() || neuTtsReader.isNarrating) Player.STATE_READY else Player.STATE_IDLE
        
        return State.Builder()
            .setAvailableCommands(
                Player.Commands.Builder()
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .add(Player.COMMAND_STOP)
                    .add(Player.COMMAND_GET_METADATA)
                    .add(Player.COMMAND_GET_TIMELINE)
                    .build()
            )
            .setPlayWhenReady(mPlayWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(playbackState)
            .setCurrentMediaItemIndex(0)
            .setPlaylist(listOf(currentMediaItemData))
            .build()
    }

    fun setSpeed(speed: Float) {
        castPlaybackRate = speed.takeIf { it.isFinite() && it > 0f } ?: 1f
        castPlayer?.setPlaybackSpeed(speed)
        if (isCasting && castPlayer?.isPlaying == true) {
            updateActivityTracking(true)
        }
    }

    fun setNarrationRate(rate: Float) {
        narrationRate = rate.takeIf { it.isFinite() && it > 0f } ?: 1f
        val playing = if (isCasting) castPlayer?.isPlaying == true
        else if (neuTtsReader.isNarrating) neuTtsReader.isPlaying
        else ttsManager.isPlaying()
        if (playing) updateActivityTracking(true)
    }

    fun castSentences(
        texts: List<String>,
        temperature: Float = 0.7f,
        lsdSteps: Int = 1
    ) {
        if (!isCasting) return
        val mediaCastServer = PlayerInstance.mediaCastServer ?: return

        ttsManager.stop()
        neuTtsReader.stop()
        stopProgressPolling()

        try { castPlayer?.stop() } catch (_: Exception) {}

        // Reset the byte-offset timeline and elapsed-time tracking.
        synchronized(timelineLock) {
            timeline.clear()
            timelineTotalBytes = 0
        }
        currentTimelineIdx = -1
        streamStartRealtimeMs = SystemClock.elapsedRealtime()
        pausedAtRealtimeMs = 0
        totalPausedMs = 0

        mediaCastServer.startTtsStream(
            sentences = texts,
            temperature = temperature,
            lsdSteps = lsdSteps,
            onSentence = { text, pcmSize ->
                synchronized(timelineLock) {
                    val start = timelineTotalBytes
                    timelineTotalBytes += pcmSize
                    timeline.add(SentenceSpan(text, start, timelineTotalBytes))
                }
            }
        )

        val streamUrl = mediaCastServer.getTtsStreamUrl()
        val mediaItem = MediaItem.Builder()
            .setMediaId("tts_stream_${System.currentTimeMillis()}")
            .setUri(streamUrl)
            .setMimeType("audio/wav")
            .setMediaMetadata(currentMediaItem.mediaMetadata)
            .build()

        castPlayer?.setMediaItems(listOf(mediaItem), 0, 0L)
        castPlayer?.prepare()
        castPlayer?.play()

        startProgressPolling()
    }

    private fun startProgressPolling() {
        if (progressHandler == null) {
            progressHandler = Handler(Looper.getMainLooper())
        }
        progressRunnable = object : Runnable {
            override fun run() {
                if (!isCasting) return

                val now = SystemClock.elapsedRealtime()

                // Accumulate paused duration while castPlayer is paused.
                if (castPlayer?.playWhenReady == false) {
                    if (pausedAtRealtimeMs == 0L) {
                        pausedAtRealtimeMs = now
                    }
                } else {
                    if (pausedAtRealtimeMs > 0L) {
                        totalPausedMs += now - pausedAtRealtimeMs
                        pausedAtRealtimeMs = 0L
                    }
                }

                val elapsed = now - streamStartRealtimeMs - totalPausedMs -
                    (if (pausedAtRealtimeMs > 0L) now - pausedAtRealtimeMs else 0L)
                
                val speed = castPlayer?.playbackParameters?.speed ?: 1.0f
                val byteOffset = elapsed * bytesPerMs * speed

                synchronized(timelineLock) {
                    var i = currentTimelineIdx + 1
                    while (i < timeline.size) {
                        val span = timeline[i]
                        if (byteOffset >= span.startByte) {
                            currentTimelineIdx = i
                            ttsManager.fireSentenceStarted(span.text)
                            i++
                        } else {
                            break
                        }
                    }
                }

                progressHandler?.postDelayed(this, 200)
            }
        }
        progressHandler?.post(progressRunnable!!)
    }

    private fun stopProgressPolling() {
        progressRunnable?.let { progressHandler?.removeCallbacks(it) }
        progressRunnable = null
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        mPlayWhenReady = playWhenReady
        if (!playWhenReady) activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_TTS)
        if (isCasting) {
            if (playWhenReady) castPlayer?.play() else castPlayer?.pause()
        } else {
            if (neuTtsReader.isNarrating) {
                if (playWhenReady) neuTtsReader.resume() else neuTtsReader.pause()
            } else {
                if (playWhenReady) ttsManager.resume() else ttsManager.pause()
            }
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        mPlayWhenReady = false
        activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_TTS)
        readerNarrationQueue.clear()
        if (isCasting) {
            castPlayer?.stop()
            stopProgressPolling()
        } else {
            ttsManager.stop()
            neuTtsReader.stop()
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        handleStop()
        castPlayer?.release()
        castPlayer = null
        return Futures.immediateVoidFuture()
    }

    override fun handleReplaceMediaItems(
        index: Int,
        newIndex: Int,
        mediaItems: MutableList<MediaItem>
    ): ListenableFuture<*> {
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        return Futures.immediateVoidFuture()
    }

    private fun updateActivityTracking(isPlaying: Boolean) {
        val ebook = currentEbook
        if (!isPlaying || ebook == null) {
            activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_TTS)
            return
        }
        val effectiveRate = narrationRate * if (isCasting) castPlaybackRate else 1f
        activityTracker.start(
            ActivityTracker.CHANNEL_EBOOK_TTS,
            ActivityTypes.EBOOK_TTS,
            ebook.id.toLong(),
            effectiveRate
        )
    }
}

/**
 * [MediaItemData.Builder]'s constructor parameter is only a timeline UID; it does not populate
 * the media item or its metadata. Set both explicitly so MediaSession notifications can read the
 * narrated ebook's title, author, and artwork from [Player.getMediaMetadata].
 */
@OptIn(UnstableApi::class)
internal fun MediaItem.toTtsMediaItemData(): SimpleBasePlayer.MediaItemData =
    SimpleBasePlayer.MediaItemData.Builder(mediaId)
        .setMediaItem(this)
        .setMediaMetadata(mediaMetadata)
        .build()
