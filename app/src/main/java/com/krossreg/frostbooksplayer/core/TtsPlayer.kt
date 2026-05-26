package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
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
import com.example.pocket_tts_engine.PocketTtsListener
import com.krossreg.frostbooksplayer.PlayerInstance
import com.example.pocket_tts_engine.PocketTtsManager
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import java.io.ByteArrayOutputStream
import java.io.File

@OptIn(UnstableApi::class)
class TtsPlayer(private val context: Context) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val ttsManager = PocketTtsManager.getInstance(context)
    private var currentEbook: EbookEntity? = null
    private var playWhenReady = false
    private var artworkData: ByteArray? = null
    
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

    init {
        ttsManager.addListener(object : PocketTtsListener {
            override fun onSentenceStarted(text: String, originalText: String) {}

            override fun onNarrationComplete() {
                playWhenReady = false
                invalidateState()
            }

            override fun onPlaybackStateChanged(isPlaying: Boolean) {
                invalidateState()
            }
        })

        try {
            val castContext = CastContext.getSharedInstance(context)
            castPlayer = CastPlayer(castContext)
            castPlayer?.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    invalidateState()
                }
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                     invalidateState()
                }
            })

            castContext.sessionManager.addSessionManagerListener(object : SessionManagerListener<CastSession> {
                override fun onSessionStarted(session: CastSession, sessionId: String) {
                    isCasting = true
                    ttsManager.stop() // Stop local playback immediately
                    currentEbook?.let { updateMediaItem(it) }
                    invalidateState()
                }
                override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                    isCasting = true
                    ttsManager.stop() // Stop local playback immediately
                    currentEbook?.let { updateMediaItem(it) }
                    invalidateState()
                }
                override fun onSessionEnded(session: CastSession, error: Int) {
                    isCasting = false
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
            // Cast not available
        }
    }

    fun setEbook(ebook: EbookEntity) {
        if (currentEbook?.id == ebook.id && artworkData != null && !isCasting) return
        
        currentEbook = ebook
        
        // Load artwork if available
        if (ebook.coverPath.isNotEmpty()) {
            try {
                val file = File(ebook.coverPath)
                if (file.exists()) {
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = 2 // Downsample for notification
                    }
                    val bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
                    if (bitmap != null) {
                        val stream = ByteArrayOutputStream()
                        bitmap.compress(Bitmap.CompressFormat.PNG, 80, stream)
                        artworkData = stream.toByteArray()
                    }
                }
            } catch (e: Exception) {
                Log.e("TtsPlayer", "Failed to load ebook cover", e)
                artworkData = null
            }
        }

        updateMediaItem(ebook)
        invalidateState()
    }

    private fun updateMediaItem(ebook: EbookEntity) {
        val mediaCastServer = PlayerInstance.mediaCastServer
        val artUrl = mediaCastServer?.getArtUrl(ebook.ebookId) ?: ""

        currentMediaItem = MediaItem.Builder()
            .setMediaId("book_${ebook.id}_tts")
            .apply {
                if (isCasting) {
                    val url = mediaCastServer?.getTtsStreamUrl() ?: ""
                    setUri(url)
                }
            }
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(ebook.name)
                    .setArtist("AI Narration")
                    .setAlbumTitle(ebook.name)
                    .setAlbumArtist(ebook.author)
                    .setArtworkUri(Uri.parse(artUrl))
                    .setDisplayTitle(ebook.name)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
                    .apply {
                        artworkData?.let {
                            setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        }
                    }
                    .build()
            )
            .build()
        
    }

    fun onPlayStarted() {
        playWhenReady = true
        invalidateState()
    }

    override fun getState(): State {
        if (isCasting) {
            val playbackState = castPlayer?.playbackState ?: Player.STATE_IDLE
            val currentMediaItem = castPlayer?.currentMediaItem
            val commands = castPlayer?.availableCommands?.let {
                Player.Commands.Builder().addAll(it).add(Player.COMMAND_GET_METADATA).build()
            } ?: Player.Commands.EMPTY

            return State.Builder()
                .setAvailableCommands(commands)
                .setPlayWhenReady(castPlayer?.playWhenReady ?: false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(playbackState)
                .setPlaylist(
                    currentMediaItem?.let {
                        listOf(
                            MediaItemData.Builder(it.mediaId)
                                .setMediaMetadata(it.mediaMetadata)
                                .build()
                        )
                    } ?: emptyList()
                )
                .build()
        }

        val playbackState = if (currentEbook != null) Player.STATE_READY else Player.STATE_IDLE
        
        val commands = Player.Commands.Builder()
            .add(Player.COMMAND_PLAY_PAUSE)
            .add(Player.COMMAND_STOP)
            .add(Player.COMMAND_GET_METADATA)
            .add(Player.COMMAND_GET_TIMELINE)
            .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
            .build()

        return State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(playbackState)
            .setPlaylist(
                listOf(
                    MediaItemData.Builder(currentMediaItem.mediaId)
                        .setMediaMetadata(currentMediaItem.mediaMetadata)
                        .setDurationUs(C.TIME_UNSET)
                        .build()
                )
            )
            .build()
    }

    fun castSentences(texts: List<String>) {
        if (!isCasting) return
        val mediaCastServer = PlayerInstance.mediaCastServer ?: return

        ttsManager.stop()

        try { castPlayer?.stop() } catch (_: Exception) {}

        // Start the continuous synthesis stream. PCM is fed into a
        // LinkedBlockingQueue as it is produced; the HTTP handler at
        // /tts/stream drains it over a single persistent connection so
        // the Cast receiver gets one seamless audio stream with zero
        // inter-sentence gaps.
        mediaCastServer.startTtsStream(texts)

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
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (isCasting) {
            castPlayer?.playWhenReady = playWhenReady
            return Futures.immediateVoidFuture()
        }
        this.playWhenReady = playWhenReady
        if (!playWhenReady) {
            ttsManager.stop()
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        if (isCasting) {
            PlayerInstance.mediaCastServer?.stopTtsStream()
            castPlayer?.stop()
            return Futures.immediateVoidFuture()
        }
        ttsManager.stop()
        playWhenReady = false
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        PlayerInstance.mediaCastServer?.stopTtsStream()
        ttsManager.stop()
        return Futures.immediateVoidFuture()
    }
    
    override fun handleReplaceMediaItems(
        index: Int,
        newIndex: Int,
        newMediaItems: MutableList<MediaItem>
    ): ListenableFuture<*> {
        if (newMediaItems.isNotEmpty()) {
            currentMediaItem = newMediaItems[0]
            invalidateState()
        }
        return Futures.immediateVoidFuture()
    }
    
    override fun handlePrepare(): ListenableFuture<*> {
        invalidateState()
        return Futures.immediateVoidFuture()
    }
}
