package com.krossreg.krossbooksmanagerplayer.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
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
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
                setShowBadge(false)
            }
            val notificationManager: NotificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.d("Media3PlayerService", "onCreate")
        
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

        // Configure the notification provider to use our channel and ID
        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setNotificationId(NOTIFICATION_ID)
            .setChannelId(CHANNEL_ID)
            .build()
        
        setMediaNotificationProvider(notificationProvider)

        val intent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        val sessionBuilder = MediaLibrarySession.Builder(this, exoPlayer, LibrarySessionCallback())
        intent?.let { sessionBuilder.setSessionActivity(it) }
        
        mediaSession = sessionBuilder.build()

        // Initial foreground call to satisfy Android requirements
        val initialNotification = createInitialNotification(audioBookPlayer)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, initialNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, initialNotification)
            }
        } catch (e: Exception) {
            Log.e("Media3PlayerService", "Failed to start foreground", e)
        }
        
        audioBookPlayer.addPlayListener(this)
        audioBookPlayer.addStateListener(this)
            
        updateMetadata(audioBookPlayer)
    }

    private fun createInitialNotification(audioBookPlayer: AudioBookPlayer): Notification {
        val currentBook = audioBookPlayer.activeBook
        val currentFile = audioBookPlayer.currentPlay
        
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pause)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (currentBook != null) {
            builder.setContentTitle(currentBook.name) // Line 1: Book Name
            val artistText = currentFile?.name ?: currentBook.author // Line 2: Chapter Name
            builder.setContentText(artistText)
            builder.setSubText(currentBook.author) // Line 3: Author
            
            val artwork = audioBookPlayer.artWork ?: currentBook.albumArt
            if (artwork is Bitmap) {
                builder.setLargeIcon(artwork)
            } else if (artwork is ByteArray) {
                val bitmap = android.graphics.BitmapFactory.decodeByteArray(artwork, 0, artwork.size)
                builder.setLargeIcon(bitmap)
            }
        } else {
            builder.setContentTitle("Krossbook")
            builder.setContentText("Audiobook service is running")
        }
        
        // Use MediaStyle to ensure the system treats this as a media notification
        mediaSession?.let { session ->
            builder.setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(session.sessionCompatToken)
                .setShowActionsInCompactView(0, 1, 2))
        }
        
        return builder.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        // If the service is already running and we get a start command (e.g. from Play action)
        // ensure our metadata is up to date.
        try {
            updateMetadata(PlayerInstance.getInstance())
        } catch (e: Exception) {}
        return result
    }

    private fun updateMetadata(audioBookPlayer: AudioBookPlayer) {
        val currentBook = audioBookPlayer.activeBook ?: return
        val currentFile = audioBookPlayer.currentPlay ?: return
        
        Log.d("Media3PlayerService", "Updating metadata for ${currentBook.name} - ${currentFile.name}")
        
        val durationMs = (currentFile.durationinSecs * 1000).toLong()
        
        // Metadata mapping: Title = Book Name, Artist = Chapter Name
        val metadata = MediaMetadata.Builder()
            .setTitle(currentBook.name)    // Line 1: Book Name
            .setArtist(currentFile.name)   // Line 2: Chapter Name
            .setSubtitle(currentBook.author) // Often used for third line/Author
            .setAlbumTitle(currentBook.name)
            .setAlbumArtist(currentBook.author)
            .setDisplayTitle(currentBook.name)
            .setIsPlayable(true)
            .setDurationMs(durationMs)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .apply {
                val artwork = audioBookPlayer.artWork ?: currentBook.albumArt
                artwork?.let { bitmapOrBytes ->
                    try {
                        if (bitmapOrBytes is Bitmap) {
                            val stream = ByteArrayOutputStream()
                            bitmapOrBytes.compress(Bitmap.CompressFormat.PNG, 100, stream)
                            setArtworkData(stream.toByteArray(), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        } else if (bitmapOrBytes is ByteArray) {
                            setArtworkData(bitmapOrBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        }
                    } catch (e: Exception) {
                        Log.e("Media3PlayerService", "Failed to process artwork", e)
                    }
                }
            }
            .build()

        mediaSession?.player?.let { player ->
            player.playlistMetadata = metadata
            
            val currentItem = player.currentMediaItem
            val uniqueMediaId = "book_${currentBook.audioBookId}_chapter_${currentFile.index}"

            if (currentItem != null && currentItem.mediaId == uniqueMediaId) {
                // If the same item, just update metadata if it's different
                if (currentItem.mediaMetadata != metadata) {
                    val updatedItem = currentItem.buildUpon()
                        .setMediaMetadata(metadata)
                        .build()
                    val currentIndex = player.currentMediaItemIndex
                    player.replaceMediaItem(currentIndex, updatedItem)
                }
            } else {
                // New item or different ID, force refresh by replacing/setting
                val mediaItem = MediaItem.Builder()
                    .setMediaId(uniqueMediaId)
                    .setUri(Uri.parse(currentFile.path))
                    .setMediaMetadata(metadata)
                    .build()
                
                val currentIndex = player.currentMediaItemIndex
                if (player.mediaItemCount > 0 && currentIndex >= 0) {
                     player.replaceMediaItem(currentIndex, mediaItem)
                } else {
                     player.setMediaItem(mediaItem)
                }
            }
        }
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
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
        // When state changes to PLAYING, ensure metadata is synced
        // This helps Media3 re-post the notification if it was swiped away
        if (state == State.PLAYING) {
            updateMetadata(PlayerInstance.getInstance())
        }
    }

    private fun updateForegroundNotification() {
        // Removing manual notify calls to prevent overriding Media3's rich notification
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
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
            // Available Player Commands: 
            // We must ensure SEEK_BACK and SEEK_FORWARD are present
            // and SEEK_TO_NEXT/PREVIOUS are removed to force the 30s buttons
            val playerCommands = Player.Commands.Builder()
                .addAllCommands()
                .add(Player.COMMAND_SEEK_BACK)
                .add(Player.COMMAND_SEEK_FORWARD)
                .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_TO_NEXT)
                .remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_TO_PREVIOUS)
                .remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .build()
                
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .build()
                
            val result = MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommands)
                .setAvailableSessionCommands(sessionCommands)
                .build()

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
            
            // Force a refresh of commands to ensure System UI updates to Rewind/Forward
            val customPlayerCommands = session.player.availableCommands.buildUpon()
                .add(Player.COMMAND_SEEK_BACK)
                .add(Player.COMMAND_SEEK_FORWARD)
                .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_TO_NEXT)
                .remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_TO_PREVIOUS)
                .remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .build()

            session.setAvailableCommands(
                controller,
                MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS,
                customPlayerCommands
            )
        }
    }
}
