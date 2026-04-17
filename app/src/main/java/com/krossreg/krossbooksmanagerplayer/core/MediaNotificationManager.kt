package com.krossreg.krossbooksmanagerplayer.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationManagerCompat
import android.support.v4.media.MediaMetadataCompat
import androidx.core.app.NotificationCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.View
import android.widget.RemoteViews



internal class MediaNotificationManager
/**
 *
 * @param player needed to create NotificationManagerCompat and listen for broadcast events from the notification
 * @param playerService Service
 * @param mediaController used to listen to media session events (play, pause, e.t.c.)
 * @param contentIntent where a user should be sent if the notification is tapped on
 * @param notificationStyle options for the notification we'll be displaying
 */
(private val mAudioPlayer: AudioBookPlayer, private val mPlayerService: PlayerService, private var mMediaController: MediaControllerCompat?, private val mContentIntent: PendingIntent?, private var mNotificationStyle: NotificationStyle?) : BroadcastReceiver() {


    private val mNotificationManager: NotificationManagerCompat = NotificationManagerCompat.from(mPlayerService)

    private val mPauseIntent: PendingIntent
    private val mPlayIntent: PendingIntent
    private val mNextIntent: PendingIntent
    private val mCancelIntent: PendingIntent
    private val mLikeIntent: PendingIntent
    private val mDislikeIntent: PendingIntent

    private var mForeground: Boolean = false

    private val callback = object : MediaControllerCompat.Callback() {

        override fun onPlaybackStateChanged(state: PlaybackStateCompat) {
            if (state.state == PlaybackStateCompat.STATE_STOPPED || state.state == PlaybackStateCompat.STATE_NONE) {
                // really we should cancel the notification, but
                // if the notification goes away and a new one isn't
                // created, we might end up with music and no notification
                Log.d("NotifactionManager","Playback state changed to STOPPED or NONE")
                return
            }

            updateNotification()
        }

        override fun onMetadataChanged(metadata: MediaMetadataCompat?) {
            Log.d("NotifactionManager","Metadata changed")

            updateNotification()
        }

        override fun onExtrasChanged(extras: Bundle?) {
            Log.d("NotifactionManager","Extras changed")

            updateNotification()
        }

        override fun onSessionDestroyed() {
            Log.d("NotifactionManager","Session destroyed")

            cancelNotification()
        }
    }

    init {
        if (mNotificationStyle == null) {
            mNotificationStyle = NotificationStyle()
        }
        val pkg = mPlayerService.packageName
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        
        mPauseIntent = PendingIntent.getBroadcast(mPlayerService, REQUEST_CODE,
                Intent(ACTION_PAUSE).setPackage(pkg), flags)
        mPlayIntent = PendingIntent.getBroadcast(mPlayerService, REQUEST_CODE,
                Intent(ACTION_PLAY).setPackage(pkg), flags)
        mNextIntent = PendingIntent.getBroadcast(mPlayerService, REQUEST_CODE,
                Intent(ACTION_NEXT).setPackage(pkg), flags)
        mCancelIntent = PendingIntent.getBroadcast(mPlayerService, REQUEST_CODE,
                Intent(ACTION_CANCEL).setPackage(pkg), flags)
        mLikeIntent = PendingIntent.getBroadcast(mPlayerService, REQUEST_CODE,
                Intent(ACTION_LIKE).setPackage(pkg), flags)
        mDislikeIntent = PendingIntent.getBroadcast(mPlayerService, REQUEST_CODE,
                Intent(ACTION_DISLIKE).setPackage(pkg), flags)

        mNotificationManager.cancelAll()

        mMediaController!!.registerCallback(callback)

        val filter = IntentFilter()
        filter.addAction(ACTION_NEXT)
        filter.addAction(ACTION_PLAY)
        filter.addAction(ACTION_PAUSE)
        filter.addAction(ACTION_CANCEL)
        filter.addAction(ACTION_LIKE)
        filter.addAction(ACTION_DISLIKE)
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mPlayerService.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            mPlayerService.registerReceiver(this, filter)
        }

        mForeground = true
        if (Build.VERSION.SDK_INT >= 26) {
            createChannel()
        }


        val notification = createNotification()
        if (notification != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mPlayerService.startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                mPlayerService.startForeground(NOTIFICATION_ID, notification)
            }
        }

        updateNotification()
    }


    @RequiresApi(21)
    private fun createMediaMetaData(): Any {

        return MediaMetadata.Builder().putText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, " ").build()
    }

    @RequiresApi(26)
    private fun createChannel() {
        val mNotificationManager = mPlayerService
                .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // The user-visible name of the channel.
        val name = "Media playback"
        // The user-visible description of the channel.
        val description = "Media playback controls"
        val importance = NotificationManager.IMPORTANCE_LOW
        val mChannel = NotificationChannel(CHANNEL_ID, name, importance)
        // Configure the notification channel.
        mChannel.description = description
        mChannel.setShowBadge(false)
        mChannel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        mNotificationManager.createNotificationChannel(mChannel)
    }

    fun cancelNotification() {
        Log.d("NotifactionManager","cancelling notification and quitting")

        if (mMediaController == null) {
            return
        }

        mMediaController!!.unregisterCallback(callback)
        mMediaController = null

        try {
            mPlayerService.unregisterReceiver(this)
            mNotificationManager.cancel(NOTIFICATION_ID)
        } catch (e: IllegalArgumentException) {
            // ignore
        }

        mPlayerService.stopForeground(true)
    }

    fun setNotificationIcons(ni: NotificationStyle) {
        mNotificationStyle = ni
        updateNotification()
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != null) {
            Log.d("NotifactionManager","Received intent with action $action")
            when (action) {
                ACTION_PAUSE -> mAudioPlayer.pause()
                ACTION_PLAY -> mAudioPlayer.play()
                ACTION_NEXT -> mAudioPlayer.skip()
               // ACTION_CANCEL -> // stopService()
            }
        }
    }

    private fun updateNotification() {
        if (mMediaController == null) {
            // nothing to do here
            return
        }

        val notification = createNotification() ?: return

        Log.d("NotifactionManager","Updating notification $notification")

        val ongoing = notification.flags and Notification.FLAG_ONGOING_EVENT != 0

        if (ongoing && !mForeground) {
            Log.d("NotifactionManager","mPlayerService.startForeground")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mPlayerService.startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                mPlayerService.startForeground(NOTIFICATION_ID, notification)
            }

            mForeground = true

        } else if (!ongoing && mForeground) {
            Log.d("NotifactionManager","mPlayerService.stopForeground(true)")
            mPlayerService.stopForeground(false)
            mNotificationManager.notify(NOTIFICATION_ID, notification)

            mForeground = false

        } else {
            Log.d("NotifactionManager","no change in fore/background")

            try {
                mNotificationManager.notify(NOTIFICATION_ID, notification)
            } catch (e: RuntimeException) {
            }

        }
    }

    // used to figure out button states
    private enum class ButtonState {
        DISABLED,
        NORMAL,
        SELECTED
    }

    @Suppress("DEPRECATION")
    private fun createNotification(): Notification? {
        if (mMediaController == null) {
            return null
        }

        var metadata: MediaMetadataCompat? = mMediaController!!.metadata
        val playbackState = mMediaController!!.playbackState

        if (metadata == null) {
            if (Build.VERSION.SDK_INT >= 21) {
                metadata = MediaMetadataCompat.fromMediaMetadata(createMediaMetaData())
            } else {

                Log.d("NotifactionManager","not creating notification with null metadata")
                return null
            }

        }

        if (playbackState == null) {
            return null
        }

        Log.d("NotifactionManager","Setting updating notification from " + metadata!!)

        var thumbsDownState = ButtonState.DISABLED

        // calculate state of thumbs down button
        if (mNotificationStyle!!.thumbsDownIcon != -1) {
            val rating = metadata.getRating(MediaMetadataCompat.METADATA_KEY_RATING)

            thumbsDownState = if (rating != null && !rating.isThumbUp) {
                ButtonState.SELECTED
            } else {
                ButtonState.NORMAL
            }

        }

        // calculate state of thumbs up button
        var thumbsUpState = ButtonState.DISABLED

        if (mNotificationStyle!!.thumbsUpIcon != -1) {
            val rating = metadata.getRating(MediaMetadataCompat.METADATA_KEY_RATING)

            thumbsUpState = if (rating != null && rating.isThumbUp) {
                ButtonState.SELECTED
            } else {
                ButtonState.NORMAL
            }
        }

        // calculate state of play/pause button
        val playPauseState: ButtonState

        if (playbackState.state == PlaybackStateCompat.STATE_PLAYING || playbackState.state == PlaybackStateCompat.STATE_BUFFERING) {
            playPauseState = ButtonState.SELECTED // (showing pause)

        } else {
            playPauseState = ButtonState.NORMAL
        }

        // calculate the state of the skip button
        val state = playbackState.state
        val onGoing = state == PlaybackStateCompat.STATE_PLAYING ||
                state == PlaybackStateCompat.STATE_SKIPPING_TO_NEXT ||
                state == PlaybackStateCompat.STATE_BUFFERING

        var skipState = ButtonState.DISABLED

        if (playbackState.actions and PlaybackStateCompat.ACTION_SKIP_TO_NEXT != 0L) {
            skipState = ButtonState.NORMAL
        }

        Log.d("NotifactionManager","Button states are: " + thumbsDownState + ", " +
                thumbsUpState + ", " + playPauseState + ", " + skipState)

        val title = metadata.getText(MediaMetadataCompat.METADATA_KEY_TITLE)
        val artist = metadata.getText(MediaMetadataCompat.METADATA_KEY_ARTIST)
        val album = metadata.getText(MediaMetadataCompat.METADATA_KEY_ALBUM)

        // build the notification
        val notificationBuilder = NotificationCompat.Builder(mPlayerService, "")

        val smallButtons = addActions(notificationBuilder, thumbsDownState, thumbsUpState, playPauseState, skipState)

        val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
                .setShowActionsInCompactView(*smallButtons)
                .setShowCancelButton(!onGoing)
                .setCancelButtonIntent(mCancelIntent)
                .setMediaSession(mMediaController!!.sessionToken)

        notificationBuilder
                .setStyle(mediaStyle)
                .setSmallIcon(mNotificationStyle!!.getSmallIcon())
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setUsesChronometer(false)
                .setContentTitle(title)
                .setContentText(artist)
                .setChannelId(CHANNEL_ID)
                .setSubText(album)
                .setColor(mNotificationStyle!!.getColor())
                .setWhen(0)
                .setShowWhen(false)
                .setOngoing(onGoing)

        if (mContentIntent != null) {
            notificationBuilder.setContentIntent(mContentIntent)
        }

        val bm = metadata.getBitmap(MediaMetadataCompat.METADATA_KEY_ART)

        if (bm != null) {
            notificationBuilder.setLargeIcon(bm)
        }

        val notification = notificationBuilder.build()

        if (Build.VERSION.SDK_INT >= 16) {
            if (mNotificationStyle!!.hasBigContentView()) {
                Log.d("NotifactionManager","adding big content view")
                val contentView = mNotificationStyle!!.bigContentView
                wireUpRemoteViews(contentView, title, artist, album, bm, thumbsDownState,
                        thumbsUpState, playPauseState, skipState, state == PlaybackStateCompat.STATE_BUFFERING, true)
                if (Build.VERSION.SDK_INT < 24) {
                    notification.bigContentView = contentView
                }
            }

        }

        // custom view handling
        if (mNotificationStyle!!.hasContentView()) {
            Log.d("NotifactionManager","adding normal content view")

            val contentView = mNotificationStyle!!.contentView

            wireUpRemoteViews(contentView, title, artist, album, bm, thumbsDownState,
                    thumbsUpState, playPauseState, skipState, state == PlaybackStateCompat.STATE_BUFFERING, false)

            if (Build.VERSION.SDK_INT < 24) {
                notification.contentView = contentView
            }
        }

        return notification
    }

    /**
     * Add the pendingIntent + icon + text combinations to the notification builder.
     * Return an array of the indexes of the actions to display in the small notification.
     *
     * @param notificationBuilder
     * @param thumbsDownState
     * @param thumbsUpState
     * @param playPauseState
     * @param skipState
     * @return
     */

    private fun addActions(notificationBuilder: NotificationCompat.Builder, thumbsDownState: ButtonState,
                           thumbsUpState: ButtonState, playPauseState: ButtonState,
                           skipState: ButtonState
    ): IntArray {

        var likeButtonCount = 0

        if (thumbsDownState != ButtonState.DISABLED) {
            val icon = if (thumbsDownState == ButtonState.NORMAL)
                mNotificationStyle!!.thumbsDownIcon
            else
                mNotificationStyle!!.thumbsDownSelectedIcon

            notificationBuilder.addAction(NotificationCompat.Action(icon, "Dislike", mDislikeIntent))

            likeButtonCount++
        }

        if (thumbsUpState != ButtonState.DISABLED) {
            val icon = if (thumbsUpState == ButtonState.NORMAL)
                mNotificationStyle!!.thumbsUpIcon
            else
                mNotificationStyle!!.thumbsUpSelectedIcon

            notificationBuilder.addAction(NotificationCompat.Action(icon, "Like", mLikeIntent))

            likeButtonCount++
        }

        if (playPauseState != ButtonState.DISABLED) {
            val label: String
            val icon: Int
            val intent: PendingIntent

            if (playPauseState == ButtonState.NORMAL) {
                label = "Play"
                icon = mNotificationStyle!!.getPlayIcon()
                intent = mPlayIntent

            } else {
                label = "Pause"
                icon = mNotificationStyle!!.getPauseIcon()
                intent = mPauseIntent
            }

            notificationBuilder.addAction(NotificationCompat.Action(icon, label, intent))
        }

        if (skipState == ButtonState.NORMAL) {
            val icon = mNotificationStyle!!.getSkipIcon()

            notificationBuilder.addAction(icon, "Next", mNextIntent)

            return intArrayOf(likeButtonCount, likeButtonCount + 1)

        } else {
            return intArrayOf(likeButtonCount)

        }
    }

    /**
     * Attach PendingIntents and icons to the given RemoteView.
     *
     * @param remoteViews
     * @param title
     * @param artist
     * @param album
     * @param bm
     * @param thumbsDownState
     * @param thumbsUpState
     * @param playPauseState
     * @param skipState
     */

    private fun wireUpRemoteViews(remoteViews: RemoteViews,
                                  title: CharSequence, artist: CharSequence, album: CharSequence,
                                  bm: Bitmap?,
                                  thumbsDownState: ButtonState, thumbsUpState: ButtonState,
                                  playPauseState: ButtonState, skipState: ButtonState,
                                  buffering: Boolean, big: Boolean) {

        if (mNotificationStyle!!.getTrackTextId() > -1) {
            remoteViews.setTextViewText(mNotificationStyle!!.getTrackTextId(), title)
        }

        if (mNotificationStyle!!.getArtistTextId() > -1) {
            remoteViews.setTextViewText(mNotificationStyle!!.getArtistTextId(), artist)
        }

        if (mNotificationStyle!!.getReleaseTextId() > -1) {
            remoteViews.setTextViewText(mNotificationStyle!!.getReleaseTextId(), album)
        }

        // buffering animation

        if (buffering) {
            if (mNotificationStyle!!.getProgressId() > -1) {
                remoteViews.setViewVisibility(mNotificationStyle!!.getProgressId(), View.VISIBLE)

                if (mNotificationStyle!!.getMediaImageId() > -1) {
                    remoteViews.setViewVisibility(mNotificationStyle!!.getMediaImageId(), View.GONE)
                }

            } else if (mNotificationStyle!!.getMediaImageId() > -1) {
                remoteViews.setViewVisibility(mNotificationStyle!!.getMediaImageId(), View.VISIBLE)
                remoteViews.setImageViewBitmap(mNotificationStyle!!.getMediaImageId(), bm)

            }
        } else {
            if (mNotificationStyle!!.getMediaImageId() > -1) {
                remoteViews.setViewVisibility(mNotificationStyle!!.getMediaImageId(), View.VISIBLE)
                remoteViews.setImageViewBitmap(mNotificationStyle!!.getMediaImageId(), bm)

                if (mNotificationStyle!!.getProgressId() > -1) {
                    remoteViews.setViewVisibility(mNotificationStyle!!.getProgressId(), View.GONE)
                }
            }
        }

        // thumbs down button

        if (thumbsDownState == ButtonState.DISABLED) {
            remoteViews.setViewVisibility(mNotificationStyle!!.getDislikeButtonId(), View.INVISIBLE)

        } else if (thumbsDownState == ButtonState.NORMAL) {
            remoteViews.setImageViewResource(mNotificationStyle!!.getDislikeButtonId(), mNotificationStyle!!.thumbsDownIcon)

            remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getDislikeButtonId(), mDislikeIntent)
            remoteViews.setViewVisibility(mNotificationStyle!!.getDislikeButtonId(), View.VISIBLE)

        } else {
            remoteViews.setImageViewResource(mNotificationStyle!!.getDislikeButtonId(), mNotificationStyle!!.thumbsDownSelectedIcon)
            remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getDislikeButtonId(), mDislikeIntent)
            remoteViews.setViewVisibility(mNotificationStyle!!.getDislikeButtonId(), View.VISIBLE)

        }

        // thumbs up button

        if (thumbsUpState == ButtonState.DISABLED) {
            remoteViews.setViewVisibility(mNotificationStyle!!.getLikeButtonId(), View.INVISIBLE)

        } else if (thumbsUpState == ButtonState.NORMAL) {
            remoteViews.setImageViewResource(mNotificationStyle!!.getLikeButtonId(), mNotificationStyle!!.thumbsUpIcon)
            remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getLikeButtonId(), mLikeIntent)
            remoteViews.setViewVisibility(mNotificationStyle!!.getLikeButtonId(), View.VISIBLE)

        } else {
            remoteViews.setImageViewResource(mNotificationStyle!!.getLikeButtonId(), mNotificationStyle!!.thumbsUpSelectedIcon)
            remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getLikeButtonId(), mLikeIntent)
            remoteViews.setViewVisibility(mNotificationStyle!!.getLikeButtonId(), View.VISIBLE)

        }

        // play/pause and cancel buttons

        if (playPauseState == ButtonState.NORMAL) {
            // show play icon when currently paused or ready for playback
            remoteViews.setImageViewResource(mNotificationStyle!!.getPlayPauseButtonId(), mNotificationStyle!!.getPlayIcon())
            remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getPlayPauseButtonId(), mPlayIntent)

        } else {
            // show pause icon when currently playing
            remoteViews.setImageViewResource(mNotificationStyle!!.getPlayPauseButtonId(), mNotificationStyle!!.getPauseIcon())
            remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getPlayPauseButtonId(), mPauseIntent)

        }

        // skip and cancel button buttons

        // The cancel button and skip button are closely tied to each other
        // because pre-lollipop devices have a bug where you can't dismiss our
        // notification, so when music is not playing we need to make sure
        // a cancel button is displayed to let the user cancel the notification,
        // and we re-use the skip button for that in some instances.

        if (Build.VERSION.SDK_INT < 21) {
            // pre-lollipop devices need logic to display the 'cancel' button

            if (mNotificationStyle!!.getCancelButtonId() == -1) {
                // no cancel button has been specified, so we re-use the skip
                // button as a cancel button

                if (playPauseState == ButtonState.NORMAL) {
                    // nothing is currently playing so render the skip button as a cancel button
                    remoteViews.setImageViewResource(mNotificationStyle!!.getSkipButtonId(), mNotificationStyle!!.getCancelIcon())
                    remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getSkipButtonId(), mCancelIntent)
                    remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.VISIBLE)

                } else if (skipState == ButtonState.NORMAL) {
                    // show the skip button when music is playing and skip is enabled
                    remoteViews.setImageViewResource(mNotificationStyle!!.getSkipButtonId(), mNotificationStyle!!.getSkipIcon())
                    remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getSkipButtonId(), mNextIntent)
                    remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.VISIBLE)

                } else {
                    // hide the skip button when skip is not enabled
                    remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.INVISIBLE)

                }

            } else {
                // cancel button is specified, so manage visibility of skip and cancel buttons

                if (playPauseState == ButtonState.NORMAL) {
                    // nothing is currently playing, so render the cancel button
                    remoteViews.setImageViewResource(mNotificationStyle!!.getCancelButtonId(), mNotificationStyle!!.getCancelIcon())
                    remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getCancelButtonId(), mCancelIntent)
                    remoteViews.setViewVisibility(mNotificationStyle!!.getCancelButtonId(), View.VISIBLE)

                    if (big) {
                        // big notification shows the skip button in addition to the cancel button

                        if (skipState == ButtonState.NORMAL) {
                            // show the skip button when skip is enabled
                            remoteViews.setImageViewResource(mNotificationStyle!!.getSkipButtonId(), mNotificationStyle!!.getSkipIcon())
                            remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getSkipButtonId(), mNextIntent)
                            remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.VISIBLE)

                        } else {
                            // hide the skip button when skip is not enabled
                            remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.INVISIBLE)
                        }

                    } else {
                        // non-big notification hides the skip when cancel button is displayed
                        remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.GONE)
                    }

                } else {
                    // music is playing, so hide the cancel button
                    remoteViews.setViewVisibility(mNotificationStyle!!.getCancelButtonId(), View.GONE)

                    if (skipState == ButtonState.NORMAL) {
                        // show the skip button when the skip is enabled
                        remoteViews.setImageViewResource(mNotificationStyle!!.getSkipButtonId(), mNotificationStyle!!.getSkipIcon())
                        remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getSkipButtonId(), mNextIntent)
                        remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.VISIBLE)

                    } else {
                        // hide the skip button when skip is not enabled
                        remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.INVISIBLE)

                    }
                }
            }


            // post-lollipop devices have no cancel button
        } else if (skipState == ButtonState.NORMAL) {
            // show the skip button when the skip is enabled on post-lollipop devices
            remoteViews.setImageViewResource(mNotificationStyle!!.getSkipButtonId(), mNotificationStyle!!.getSkipIcon())
            remoteViews.setOnClickPendingIntent(mNotificationStyle!!.getSkipButtonId(), mNextIntent)
            remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.VISIBLE)

        } else {
            // hide the skip button when skip is not enabled on post-lollipop devices
            remoteViews.setViewVisibility(mNotificationStyle!!.getSkipButtonId(), View.INVISIBLE)

        }
    }

    companion object {

        private const val CHANNEL_ID = "media_playback_channel"

        const val ACTION_PAUSE = "com.krossreg.krossbooksmanagerplayer.pause"
        const val ACTION_PLAY = "com.krossreg.krossbooksmanagerplayer.play"
        const val ACTION_NEXT = "com.krossreg.krossbooksmanagerplayer.next"
        const val ACTION_CANCEL = "com.krossreg.krossbooksmanagerplayer.cancel"
        const val ACTION_LIKE = "com.krossreg.krossbooksmanagerplayer.like"
        const val ACTION_DISLIKE = "com.krossreg.krossbooksmanagerplayer.dislike"

        private const val NOTIFICATION_ID = 53376
        private const val REQUEST_CODE = 808
    }

}
