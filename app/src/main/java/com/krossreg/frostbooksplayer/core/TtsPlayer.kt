package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import com.krossreg.frostbooksplayer.core.statistics.ActivityTracker
import com.krossreg.frostbooksplayer.core.tts.NarrationListener
import com.krossreg.frostbooksplayer.core.tts.TtsEngines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.ByteArrayOutputStream
import java.io.File

@OptIn(UnstableApi::class)
class TtsPlayer(private val context: Context) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val activityTracker = ActivityTracker.get(context)
    private var currentEbook: EbookEntity? = null
    private var mPlayWhenReady = false
    private var narrationRate = 1f
    private var castPlaybackRate = 1f
    private var artworkData: ByteArray? = null
    private val readerNarrationQueue = ReaderNarrationQueue()

    /** The narration engine selected at call time — survives engine switches made after construction. */
    private fun activeEngine() = TtsEngines.active(context)

    // Byte-offset timeline for Cast playback. Populated as sentences are
    // synthesized and advanced from the receiver's media position, so prepare
    // and buffering time is not mistaken for audible playback.
    private data class SentenceSpan(val text: String, val startByte: Long, val endByte: Long)
    private val timeline = mutableListOf<SentenceSpan>()
    private val timelineLock = Any()
    @Volatile private var timelineTotalBytes: Long = 0
    private var currentTimelineIdx = -1
    private var progressHandler: Handler? = null
    private var progressRunnable: Runnable? = null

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

    init {
        // Register on every engine so session state tracks whichever one is
        // currently selected, including switches made after construction.
        TtsEngines.allEngines(context).forEach { engine ->
            engine.addListener(object : NarrationListener {
                override fun onSentenceStarted(text: String, originalText: String) {}

                override fun onNarrationComplete() {
                    readerNarrationQueue.clear()
                    mPlayWhenReady = false
                    activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_TTS)
                    invalidateState()
                }

                override fun onPlaybackStateChanged(isPlaying: Boolean) {
                    updateActivityTracking(isPlaying)
                    invalidateState()
                }
            })
        }

        // Google Cast requires CastContext creation and listener registration on
        // the main looper. Posting also makes ebook-first startup deterministic.
        Handler(Looper.getMainLooper()).post {
            try {
                val castContext = CastContext.getSharedInstance(context)
                    castPlayer = CastPlayer(castContext)
                    castPlayer?.addListener(object : Player.Listener {
                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            updateActivityTracking(isPlaying)
                            invalidateState()
                        }
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == Player.STATE_ENDED) {
                                stopProgressPolling()
                                activeEngine().fireNarrationComplete()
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
                            activeEngine().stop() // Stop local playback immediately
                            currentEbook?.let { updateMediaItem(it) }
                            invalidateState()
                        }
                        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                            isCasting = true
                            activeEngine().stop() // Stop local playback immediately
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
            } catch (e: Exception) {
                Log.w("TtsPlayer", "Cast initialization unavailable", e)
            }
        }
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
        updateActivityTracking(if (isCasting) castPlayer?.isPlaying == true else activeEngine().isPlaying())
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

        val playbackState = if (activeEngine().isNarrating()) Player.STATE_READY else Player.STATE_IDLE
        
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
        val playing = if (isCasting) castPlayer?.isPlaying == true else activeEngine().isPlaying()
        if (playing) updateActivityTracking(true)
    }

    fun castSentences(
        texts: List<String>,
        temperature: Float = 0.7f,
        lsdSteps: Int = 1
    ) {
        if (!isCasting) return
        val mediaCastServer = PlayerInstance.mediaCastServer ?: return

        activeEngine().stop()
        stopProgressPolling()

        try { castPlayer?.stop() } catch (_: Exception) {}

        // Reset the byte-offset timeline.
        synchronized(timelineLock) {
            timeline.clear()
            timelineTotalBytes = 0
        }
        currentTimelineIdx = -1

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

                val player = castPlayer
                if (player?.isPlaying != true) {
                    progressHandler?.postDelayed(this, 200)
                    return
                }
                // Cast's position is content time: it begins after receiver
                // preparation and already accounts for playback speed. The
                // byte rate follows the ACTIVE engine — a Supertonic stream is
                // 44.1 kHz while Pocket streams at 24 kHz.
                val bytesPerMs = activeEngine().bytesPerMillisecond()
                val byteOffset = player.currentPosition.coerceAtLeast(0L) * bytesPerMs

                synchronized(timelineLock) {
                    var i = currentTimelineIdx + 1
                    while (i < timeline.size) {
                        val span = timeline[i]
                        if (byteOffset >= span.startByte) {
                            currentTimelineIdx = i
                            activeEngine().fireSentenceStarted(span.text)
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
            if (playWhenReady) activeEngine().resume() else activeEngine().pause()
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
            activeEngine().stop()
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
