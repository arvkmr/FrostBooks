package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.example.pocket_tts_engine.PocketTtsListener
import com.example.pocket_tts_engine.PocketTtsManager
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import java.io.ByteArrayOutputStream
import java.io.File

@OptIn(UnstableApi::class)
class TtsPlayer(context: Context) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val ttsManager = PocketTtsManager.getInstance(context)
    private var currentEbook: EbookEntity? = null
    private var playWhenReady = false
    private var artworkData: ByteArray? = null
    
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
    }

    fun setEbook(ebook: EbookEntity) {
        if (currentEbook?.id == ebook.id && artworkData != null) return
        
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
        currentMediaItem = MediaItem.Builder()
            .setMediaId("book_${ebook.id}_tts")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(ebook.name)
                    .setArtist("AI Narration")
                    .setAlbumTitle(ebook.name)
                    .setAlbumArtist(ebook.author)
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

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReady = playWhenReady
        if (playWhenReady) {
            ttsManager.resume()
        } else {
            ttsManager.pause()
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        ttsManager.stop()
        playWhenReady = false
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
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
