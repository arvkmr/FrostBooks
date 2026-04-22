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
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this)
            .setNotificationId(NOTIFICATION_ID)
            .setChannelId(CHANNEL_ID)
            .build())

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
            builder.setContentTitle(currentBook.name)
            val contentText = if (currentBook.author.isNotBlank()) currentBook.author else currentFile?.name ?: "Playing..."
            builder.setContentText(contentText)
            audioBookPlayer.artWork?.let { builder.setLargeIcon(it) }
        } else {
            builder.setContentTitle("Krossbook")
            builder.setContentText("Audiobook service is running")
        }
        
        // Use MediaStyle to ensure the system treats this as a media notification
        mediaSession?.let { session ->
            builder.setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(session.sessionCompatToken)
                .setShowActionsInCompactView(0, 1, 2)) // Play/Pause and Seek
        }
        
        return builder.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return super.onStartCommand(intent, flags, startId)
    }

    private fun updateMetadata(audioBookPlayer: AudioBookPlayer) {
        val currentBook = audioBookPlayer.activeBook ?: return
        val currentFile = audioBookPlayer.currentPlay ?: return
        
        Log.d("Media3PlayerService", "Updating metadata for ${currentBook.name}")
        
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(currentFile.name)
            .setArtist(currentBook.author)
            .setAlbumTitle(currentBook.name)
            .setAlbumArtist(currentBook.author)
            .setDisplayTitle(currentFile.name)
            .setSubtitle(currentBook.name)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
        
        audioBookPlayer.artWork?.let { bitmap ->
            try {
                val stream = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                metadataBuilder.setArtworkData(stream.toByteArray(), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            } catch (e: Exception) {
                Log.e("Media3PlayerService", "Failed to compress artwork", e)
            }
        }

        val metadata = metadataBuilder.build()

        mediaSession?.player?.let { player ->
            player.playlistMetadata = metadata
            
            val currentItem = player.currentMediaItem
            if (currentItem != null) {
                // Only replace if metadata actually changed to avoid stuttering
                if (currentItem.mediaMetadata.title != metadata.title || 
                    currentItem.mediaMetadata.albumTitle != metadata.albumTitle) {
                    val updatedItem = currentItem.buildUpon()
                        .setMediaMetadata(metadata)
                        .build()
                    val currentIndex = player.currentMediaItemIndex
                    if (player.mediaItemCount > currentIndex) {
                        player.replaceMediaItem(currentIndex, updatedItem)
                    }
                }
            } else {
                val mediaItem = MediaItem.Builder()
                    .setMediaId(currentBook.audioBookId.toString())
                    .setUri(Uri.parse(currentFile.path))
                    .setMediaMetadata(metadata)
                    .build()
                player.setMediaItem(mediaItem)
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
    }

    override fun onStateChanged(state: State) {
        updateForegroundNotification()
    }

    private fun updateForegroundNotification() {
        val audioBookPlayer = try { PlayerInstance.getInstance() } catch (e: Exception) { return }
        val notification = createInitialNotification(audioBookPlayer)
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, notification)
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
            // Enable all commands necessary for the notification UI (progress bar and controls)
            val playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                .add(Player.COMMAND_PLAY_PAUSE)
                .add(Player.COMMAND_STOP)
                .add(Player.COMMAND_SEEK_BACK)
                .add(Player.COMMAND_SEEK_FORWARD)
                .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                .build()
                
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .build()
                
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommands)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }
    }
}
