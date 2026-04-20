package com.krossreg.krossbooksmanagerplayer.core

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Binder
import android.os.IBinder
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.RatingCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.KeyEvent

import com.krossreg.krossbooksmanagerplayer.*

internal class PlayerService : Service(), StateListener, LikeStatusChangeListener, PlayListener,
    NotificationDataListener {


    private var mBinder: IBinder = LocalBinder()
    private lateinit var mAudioPlayer: AudioBookPlayer
    private var mMediaSession: MediaSessionCompat? = null
    private var mState: Int = 0
    private var mNotificationManager: MediaNotificationManager? = null


    private val mCallback = object : MediaSessionCompat.Callback() {
        override fun onPlay() {
            Log.d("Player Service", "media session play")
            mAudioPlayer.play()
        }

        override fun onPause() {
            Log.d("Player Service","media session paused")
            mAudioPlayer.pause()
        }

        override fun onSkipToNext() {
            Log.d("Player Service", "media session skip")
            mAudioPlayer.skip()
        }

        override fun onStop() {
            Log.d("Player Service", "media session stopped")
            mAudioPlayer.pause()
            destroyMediaSession()
        }

        override fun onSetRating(rating: RatingCompat) {
           // like or dislike book
        }

    }

    override fun onBind(intent: Intent): IBinder? {
        return mBinder
    }

    fun setPlayer(player: AudioBookPlayer) {
        mAudioPlayer = player
        mAudioPlayer.addStateListener(this)
        mAudioPlayer.addPlayListener(this)
        mAudioPlayer.setNotificationDataListener(this)
        mState = mapStateToState(mAudioPlayer.state)
        updateState(true)
        updateMetaData()
    }

    override fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float
    ) {

    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {

    }

    override fun onStateChanged(state: State) {
        mState = mapStateToState(state)
        updateState(false)
    }


    override fun onLikeStatusChanged(audioFile: AudioFile) {
        updateMetaData()
    }

    override fun onPendingIntentChanged() {
        updateState(true)

    }

    override fun onNotificationStyleChanged() {
        updateState(true)
        if (mNotificationManager != null && mAudioPlayer.notificationStyle != null) {
            mNotificationManager!!.setNotificationIcons(mAudioPlayer.notificationStyle!!)
        }
    }

    override fun onArtWorkChanged(bitmap: Bitmap) {
        updateMetaData()
    }

    inner class LocalBinder : Binder() {
        val playerInstance: PlayerService
            get() = this@PlayerService
    }

    override fun onCreate() {
        super.onCreate()
    }

    override fun onDestroy() {
        if (mNotificationManager != null) {
            mNotificationManager!!.cancelNotification()
        }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    private fun createDefaultContentIntent(): PendingIntent? {
        val manager = this.packageManager

        val i = manager.getLaunchIntentForPackage(this.applicationInfo.packageName) ?: return null

        i.addFlags(Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        val flags = PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(this.applicationContext, 0, i, flags)

    }

    private fun mapStateToState(playerState: State): Int {
        when (playerState) {
            State.PAUSED -> return PlaybackStateCompat.STATE_PAUSED

            State.PLAYING -> return PlaybackStateCompat.STATE_PLAYING

            State.STALLED -> return PlaybackStateCompat.STATE_BUFFERING

            else -> return PlaybackStateCompat.STATE_STOPPED
        }
    }

    private fun updateState(forceUpdateNotification: Boolean) {
        if (mMediaSession == null || forceUpdateNotification) {
            // create a session if playback has just started
            if (mState != PlaybackStateCompat.STATE_PLAYING) {
                // Ignoring state update since playback hasn't started yet")
                return
            }

            val receiver = ComponentName(this.packageName, RemoteReceiver::class.java.name)

            // Create PendingIntent with FLAG_IMMUTABLE to fix Android S+ crash
            val pendingIntent = PendingIntent.getBroadcast(
                this,
                0,
                Intent(this, RemoteReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            mMediaSession = MediaSessionCompat(this, "AudioBook Player", receiver, pendingIntent)
            mMediaSession!!.setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS)
            mMediaSession!!.setCallback(mCallback)
            mMediaSession!!.isActive = true
            var intent = mAudioPlayer.pendingIntent
            if (intent == null) {
                intent = createDefaultContentIntent()
            }
            setPs()
            updateMetaData()
            mNotificationManager = MediaNotificationManager(mAudioPlayer, this, mMediaSession!!.controller, intent, mAudioPlayer.notificationStyle)

        } else if (mState == PlaybackStateCompat.STATE_NONE || mState == PlaybackStateCompat.STATE_STOPPED) {

            destroyMediaSession()
            return
        }

        var capabilities = PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_STOP or
                PlaybackStateCompat.ACTION_SET_RATING


        capabilities = capabilities or PlaybackStateCompat.ACTION_SKIP_TO_NEXT

        val rate = if (mState == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0.0f

        Log.d("PlayerService","Updating playback state")
        val ps = PlaybackStateCompat.Builder()
                .setState(mState, mAudioPlayer.currentPlaybackTime.toLong() * 1000, rate)
                .setActions(capabilities)
                .build()

        mMediaSession!!.setPlaybackState(ps)
    }

    private fun setPs() {

        var capabilities = PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_STOP or
                PlaybackStateCompat.ACTION_SET_RATING


        Log.d("PlayerService","Updating playback state")
        capabilities = capabilities or PlaybackStateCompat.ACTION_SKIP_TO_NEXT

        val rate = if (mState == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0.0f

        val ps = PlaybackStateCompat.Builder()
                .setState(mState, (mAudioPlayer.currentPlaybackTime * 1000).toLong(), rate)
                .setActions(capabilities)
                .build()

        mMediaSession!!.setPlaybackState(ps)
    }

    private fun updateMetaData() {
        if (mMediaSession == null) {
            return
        }
        // Update meta data

        val builder = MediaMetadataCompat.Builder()

        if (mAudioPlayer.currentPlay == null) {
            Log.d("PlayerService","(metadata will be empty)")

        } else {

            if (mAudioPlayer.currentPlay != null) {
                builder.putString(MediaMetadataCompat.METADATA_KEY_TITLE, mAudioPlayer.currentPlay?.name)
                        .putString(MediaMetadataCompat.METADATA_KEY_AUTHOR, mAudioPlayer.activeBook?.author)
                        .putString(MediaMetadataCompat.METADATA_KEY_GENRE, mAudioPlayer.activeBook?.genre)
            }
            if (mAudioPlayer.artWork != null) {
                builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, mAudioPlayer.artWork)
                builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, mAudioPlayer.artWork)
            }


        }
        val md = builder.build()
        mMediaSession!!.setMetadata(md)
    }

    inner class RemoteReceiver : BroadcastReceiver() {

        override fun onReceive(context: Context, intent: Intent) {

            // Unlikely to be called after API 21

            if (Intent.ACTION_MEDIA_BUTTON == intent.action) {
                val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)

                if (event != null && event.action == KeyEvent.ACTION_DOWN) {
                    val state = mAudioPlayer.state

                    when (event.keyCode) {

                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (state === State.PAUSED) {
                            mAudioPlayer.play()

                        } else if (state === State.PLAYING) {
                            mAudioPlayer.pause()

                        }

                        KeyEvent.KEYCODE_MEDIA_PAUSE -> if (state === State.PLAYING) {
                            mAudioPlayer.pause()
                        }

                        KeyEvent.KEYCODE_MEDIA_PLAY -> if (state === State.PAUSED) {
                            mAudioPlayer.play()

                        }
                    }
                }

            }

        }

    }

    private fun destroyMediaSession() {

        if (mMediaSession != null) {
            mMediaSession!!.release()
            mMediaSession = null

            if (mNotificationManager != null) {
                mNotificationManager!!.cancelNotification()
                mNotificationManager = null
            }
        }
    }



}
