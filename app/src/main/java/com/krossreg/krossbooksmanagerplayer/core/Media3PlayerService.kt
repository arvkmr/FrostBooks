package com.krossreg.krossbooksmanagerplayer.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import java.io.ByteArrayOutputStream

@OptIn(UnstableApi::class)
class Media3PlayerService : MediaLibraryService(), PlayListener, StateListener {

    private var mediaSession: MediaLibrarySession? = null

    companion object {
        private const val NOTIFICATION_ID = 53376
        private const val CHANNEL_ID = "media_playback_channel"
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Media Playback"
            val descriptionText = "Media playback controls"
            // Use DEFAULT importance for media notifications - HIGH may require user permission
            val importance = NotificationManager.IMPORTANCE_DEFAULT
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
                setShowBadge(false)
                // Enable sound and vibration for media notifications
                setSound(null, null)
            }
            val notificationManager: NotificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
            Log.d("Media3PlayerService", "Notification channel created: $CHANNEL_ID")
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.d("Media3PlayerService", "onCreate - Starting service initialization")
        
        createNotificationChannel()

        val audioBookPlayer = try {
            PlayerInstance.getInstance()
        } catch (e: Exception) {
            Log.e("Media3PlayerService", "PlayerInstance not initialized", e)
            stopSelf()
            return
        }

        val exoPlayer = (audioBookPlayer.getCurrentPlayer() as? ExoAudioPlayer)?.exoPlayer
        if (exoPlayer == null) {
            Log.e("Media3PlayerService", "ExoPlayer not found")
            stopSelf()
            return
        }
        
        Log.d("Media3PlayerService", "ExoPlayer found, initializing MediaSession")

        // Configure the notification provider with latest Media3 1.5.0 features
        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setNotificationId(NOTIFICATION_ID)
            .setChannelId(CHANNEL_ID)
            .build()
        
        setMediaNotificationProvider(notificationProvider)
        Log.d("Media3PlayerService", "MediaNotificationProvider set")

        val intent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        val sessionBuilder = MediaLibrarySession.Builder(this, exoPlayer, LibrarySessionCallback())
        intent?.let { sessionBuilder.setSessionActivity(it) }
        
        mediaSession = sessionBuilder.build()
        Log.d("Media3PlayerService", "MediaSession created: ${mediaSession != null}")

        // NOTE: We do NOT call startForeground() manually here.
        // Media3's MediaLibraryService handles foreground notifications automatically
        // through the DefaultMediaNotificationProvider when playback starts.
        // The notification will be posted when the player starts playing.

        audioBookPlayer.addPlayListener(this)
        audioBookPlayer.addStateListener(this)
            
        // Update metadata so the notification has correct info when it's posted
        updateMetadata(audioBookPlayer)
        Log.d("Media3PlayerService", "Service initialization complete")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        Log.d("Media3PlayerService", "onStartCommand: startId=$startId")
        // If the service is already running and we get a start command (e.g. from Play action)
        // ensure our metadata is up to date.
        try {
            updateMetadata(PlayerInstance.getInstance())
        } catch (e: Exception) {
            Log.e("Media3PlayerService", "Error updating metadata in onStartCommand", e)
        }
        return result
    }

    private fun updateMetadata(audioBookPlayer: AudioBookPlayer) {
        val currentBook = audioBookPlayer.activeBook ?: run {
            Log.w("Media3PlayerService", "No active book, cannot update metadata")
            return
        }
        val currentFile = audioBookPlayer.currentPlay ?: run {
            Log.w("Media3PlayerService", "No current file, cannot update metadata")
            return
        }
        
        Log.d("Media3PlayerService", "Updating metadata for ${currentBook.name} - ${currentFile.name}")
        
        val durationMs = (currentFile.durationinSecs * 1000).toLong()
        
        // Build artwork bytes for MediaItem
        var artworkBytes: ByteArray? = null
        val artwork = audioBookPlayer.artWork ?: currentBook.albumArt
        artwork?.let { bitmapOrBytes ->
            try {
                if (bitmapOrBytes is Bitmap) {
                    val stream = ByteArrayOutputStream()
                    bitmapOrBytes.compress(Bitmap.CompressFormat.PNG, 100, stream)
                    artworkBytes = stream.toByteArray()
                    Log.d("Media3PlayerService", "Artwork converted from Bitmap, size: ${artworkBytes?.size} bytes")
                } else if (bitmapOrBytes is ByteArray) {
                    artworkBytes = bitmapOrBytes
                    Log.d("Media3PlayerService", "Artwork is ByteArray, size: ${artworkBytes.size} bytes")
                }
            } catch (e: Exception) {
                Log.e("Media3PlayerService", "Failed to process artwork", e)
            }
        } ?: Log.w("Media3PlayerService", "No artwork found")
        
        // Create MediaMetadata with artwork
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(currentBook.name)    // Line 1: Book Name
            .setArtist(currentFile.name)   // Line 2: Chapter Name
            .setSubtitle(currentBook.author) // Often used for third line/Author
            .setAlbumTitle(currentBook.name)
            .setAlbumArtist(currentBook.author)
            .setDisplayTitle(currentBook.name)
            .setIsPlayable(true)
            .setDurationMs(durationMs)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
        
        // Set artwork on metadata - this is required for the notification to display the cover art
        artworkBytes?.let { bytes ->
            metadataBuilder.setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            Log.d("Media3PlayerService", "Artwork set on MediaMetadata, size: ${bytes.size} bytes")
        }
        val metadata = metadataBuilder.build()

        // Create MediaItem with metadata and artwork
        val uniqueMediaId = "book_${currentBook.audioBookId}_chapter_${currentFile.index}"
        val mediaItem = MediaItem.Builder()
            .setMediaId(uniqueMediaId)
            .setUri(Uri.parse(currentFile.path))
            .setMediaMetadata(metadata)
            .build()
        
        mediaSession?.player?.let { player ->
            player.playlistMetadata = metadata
            
            val currentItem = player.currentMediaItem

            if (currentItem != null && currentItem.mediaId == uniqueMediaId) {
                // If the same item, just update metadata if it's different
                if (currentItem.mediaMetadata != metadata) {
                    val updatedItem = mediaItem.buildUpon()
                        .setMediaMetadata(metadata)
                        .build()
                    val currentIndex = player.currentMediaItemIndex
                    player.replaceMediaItem(currentIndex, updatedItem)
                    Log.d("Media3PlayerService", "Metadata updated for current item at index $currentIndex")
                }
            } else {
                // New item or different ID, force refresh by replacing/setting
                val currentIndex = player.currentMediaItemIndex
                if (player.mediaItemCount > 0 && currentIndex >= 0) {
                     player.replaceMediaItem(currentIndex, mediaItem)
                     Log.d("Media3PlayerService", "Replaced media item at index $currentIndex")
                } else {
                     player.setMediaItem(mediaItem)
                     Log.d("Media3PlayerService", "Set new media item")
                }
            }
        } ?: Log.e("Media3PlayerService", "Player is null, cannot update metadata")
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        Log.d("Media3PlayerService", "onBookStarted: ${book.name} - ${file.name}")
        updateMetadata(PlayerInstance.getInstance())
        updateForegroundNotification()
    }

    override fun onProgressUpdate(file: AudioFile, book: AudioBook, elapsedTime: Float, duration: Float) {
        // We don't need to update the notification on every progress tick;
        // Media3 handles the progress bar sync automatically via the session.
        // However, we occasionally ensure metadata is synced if it's missing
        if (mediaSession?.player?.currentMediaItem?.mediaMetadata?.title != book.name) {
            updateMetadata(PlayerInstance.getInstance())
        }
    }

    override fun onStateChanged(state: State) {
        Log.d("Media3PlayerService", "onStateChanged: $state")
        // When state changes to PLAYING, ensure metadata is synced
        // This helps Media3 re-post the notification if it was swiped away
        if (state == State.PLAYING) {
            updateMetadata(PlayerInstance.getInstance())
        }
    }

    private fun updateForegroundNotification() {
        // Media3 handles foreground notifications automatically through the notification provider.
        // No manual notification posting is needed.
        // The notification will be posted when the player starts playing.
        Log.d("Media3PlayerService", "updateForegroundNotification - Media3 handles this automatically")
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d("Media3PlayerService", "onTaskRemoved")
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0 || player.playbackState == Player.STATE_ENDED) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        Log.d("Media3PlayerService", "onDestroy")
        try {
            PlayerInstance.getInstance().removePlayListener(this)
            PlayerInstance.getInstance().removeStateListener(this)
        } catch (e: Exception) {}
        
        mediaSession?.run {
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    private inner class LibrarySessionCallback : MediaLibrarySession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            Log.d("Media3PlayerService", "onConnect - Building player commands")
            // Build explicit command list with all needed controls
            val playerCommands = Player.Commands.Builder()
                .add(Player.COMMAND_SEEK_BACK)
                .add(Player.COMMAND_SEEK_FORWARD)
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_PLAY_PAUSE)
                .build()
                
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .build()
                
            val result = MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommands)
                .setAvailableSessionCommands(sessionCommands)
                .build()

            Log.d("Media3PlayerService", "onConnect - Player commands set: $playerCommands")

            // Update metadata on connect to ensure the controller (SystemUI) has latest info
            try {
                updateMetadata(PlayerInstance.getInstance())
            } catch (e: Exception) {
                Log.e("Media3PlayerService", "Error updating metadata on connect", e)
            }

            return result
        }

        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            super.onPostConnect(session, controller)
            Log.d("Media3PlayerService", "onPostConnect - Refreshing commands")
            
            // Force a refresh of commands to ensure System UI shows all buttons
            val customPlayerCommands = Player.Commands.Builder()
                .add(Player.COMMAND_SEEK_BACK)
                .add(Player.COMMAND_SEEK_FORWARD)
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_PLAY_PAUSE)
                .build()

            session.setAvailableCommands(
                controller,
                MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS,
                customPlayerCommands
            )
            
            Log.d("Media3PlayerService", "onPostConnect - Commands refreshed")
        }
    }
}
