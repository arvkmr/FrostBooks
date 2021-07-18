package com.krossreg.krossbooksmanagerplayer

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.*
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi


import org.json.JSONArray

import java.util.concurrent.atomic.AtomicBoolean

import kotlinx.coroutines.*
import java.util.*
import kotlin.collections.ArrayList



class AudioBookPlayer private constructor(private val mContext: Context) {


    private lateinit var mPlayer: MixingAudioPlayer

    private lateinit var mExoAudioPlayer: ExoAudioPlayer

    // state variables
    private var mLastUpdate = 0f
    private var mVolume = 1f
    private var mTransientVolume = 1f
    private var mResumePlaybackOnAudioFocusGain = false
    private var mState = State.READY_TO_PLAY

    // convenience
    private val mAudioManager = mContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mPlayHistory = ArrayList<AudioFile>()

    // coroutine coordination
    private val ioScope = CoroutineScope(Dispatchers.IO)

    //
    // Event listeners that clients can subscribe to
    //

    private val mStateListeners = ArrayList<StateListener>()
    private val mPlayListeners = ArrayList<PlayListener>()
    private val mLikeStatusChangeListener = ArrayList<LikeStatusChangeListener>()
    private var mNotificationDataListener: NotificationDataListener? = null


    private var networkMonitor:ConnectionStateMonitor? = null


    /**
     * This PendingIntent is attached to any Notification created
     */

    var pendingIntent: PendingIntent? = null
        set(pendingIntent) {
            field = pendingIntent
            mNotificationDataListener?.onPendingIntentChanged()

        }

    /**
     * The current [NotificationStyle] in use by [Adaptr].
     */
    var notificationStyle: NotificationStyle? = NotificationStyle()
        set(notificationStyle) {
            field = notificationStyle
            mNotificationDataListener?.onNotificationStyleChanged()

        }

    /**
     * Artwork associated with the current book
     *
     * @return Bitmap
     */
    var artWork: Bitmap? = null
        private set(bitmap) {
            field = bitmap
            if (bitmap != null) {
                mNotificationDataListener?.onArtWorkChanged(bitmap)
            }
        }


    // Need for audio focus management
    private val afChangeListener: AudioManager.OnAudioFocusChangeListener  =  AudioManager.OnAudioFocusChangeListener { focusChange: Int ->

        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
            if (mState == State.PLAYING ||
                        mState == State.STALLED) {
                    mPlayer.pause()

                    mResumePlaybackOnAudioFocusGain = true

                } else {
                    mResumePlaybackOnAudioFocusGain = false

                }
                Log.i("AudioPlayer","AUDIOFOCUS_LOSS_TRANSIENT")

            }
            AudioManager.AUDIOFOCUS_LOSS -> {

                mPlayer.pause()
                mResumePlaybackOnAudioFocusGain = false

                Log.i("AudioPlayer","AUDIOFOCUS_LOSS")

            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                mTransientVolume = mVolume / 5
                mPlayer.volume = mVolume / 5

                mResumePlaybackOnAudioFocusGain = false

                Log.i("AudioPlayer","AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK")

            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                Log.i("AudioPlayer","AUDIOFOCUS_GAIN")

                if (mTransientVolume != mVolume) {
                    mTransientVolume = mVolume
                    mPlayer.volume = mVolume

                }

                when (mResumePlaybackOnAudioFocusGain) {

                    true -> {
                        this@AudioBookPlayer.play()
                        mResumePlaybackOnAudioFocusGain = false
                    }
                    else -> Unit
                }
            }
            else -> Unit
        }
    }

    /**
     * Get currently playing song or null if no song is playing.
     *
     * @return [Play]
     */

    //Read only no need to thread check
    val currentPlay: AudioFile?
        get() {
            return mPlayer.currentPlay
        }



    /**
     * Get the playback time of the current song or 0.
     *
     * @return Playback time in seconds
     */

    val currentPlaybackTime: Float
        get() = mPlayer.currentPlayTime

    /**
     * Total length of the track or 0.
     *
     * @return Length of track in seconds.
     */
    val currentPlayDuration: Float
        get() = mPlayer.currentPlayDuration


    private val focusLock = Any()
    private var focusRequest: AudioFocusRequest? = null

    /**
     * History of items played since the app installed
     * todo: make it persistent by saving data
     */
    val playHistory: ArrayList<AudioFile>
        get() = mPlayHistory

    /**
     * The current state of the FeedAudioPlayer.
     */

    var state: State
        get() = mState
        private set(state) {
            if (state == mState) return
            Log.d("AudioPlayer","state change $mState -> $state")
            mState = state

            for (listener in mStateListeners) {
                listener.onStateChanged(mState)
            }
        }



    /**
     * Assigning a new value to this property will will cause the
     * current song to immediately stop and the next song in the new active
     * book will begin loading. If the player is playing while this
     * call is made, playback will immediately start in the new active station.
     */
    var activeBook: AudioBook? = null

        private set(book) {
            if(book != null)
                setActiveAudioBook(book)
        }

    // Exo Mixing Audio Player Events


    val mixingAudioPlayerEventListener = object : MixingAudioPlayer.EventListener {

        var elapsedTime = 0f
        var elapsedTimeCounter = 0f
        override fun onPlayItemReadyForPlayback(play: AudioFile) {
            Log.d("AudioPlayer","play has become ready for playback: $play")

            if (mState == State.READY_TO_PLAY) {

            }
        }

        override fun onPlayItemBeganPlayback(play: AudioFile) {
                mPlayHistory.add(play)
                for (pl in mPlayListeners) {
                    pl.onPlayStarted(play)
                }
        }

        override fun onPlayItemFinishedPlayback(play: AudioFile, reason: Int, error: Exception?) {
            elapsedTime = 0f
            elapsedTimeCounter = 0f
            mLastUpdate = 0f

            Log.d("AudioPlayer","Play has finished: $play with reason $reason" + error?.message)
             // todo mark as finished
        }

        override fun onPlayFailedToPrepare(play: AudioFile, error: Exception) {
            Log.d("AudioPlayer","Play failed to prepare: $play \n" + error.stackTrace)

        }

        override fun onProgressUpdate(play: AudioFile, elapsedTime: Float, duration: Float) {


            for (listener in mPlayListeners) {
                listener.onProgressUpdate(play, elapsedTime, duration)
            }

        }

        // Map mixing player states to Audio Player states
        override fun onPlayerStateChanged(playerState: State) {

            state = playerState
            for (listener in mStateListeners) {
                listener.onStateChanged(playerState)
            }
        }
    }




    @RequiresApi(21)
    inner class ConnectionStateMonitor : ConnectivityManager.NetworkCallback() {

        private val networkRequest: NetworkRequest = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).addTransportType(NetworkCapabilities.TRANSPORT_VPN).addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()

        fun enable(context: Context) {
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

            connectivityManager.registerNetworkCallback(networkRequest, this)
        }

        fun disable(context: Context) {
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

           try {
               connectivityManager.unregisterNetworkCallback( this)
           } catch (e:Exception){
               Log.e("AudioPlayer",e.toString())
           }
        }
        override fun onAvailable(network: Network) {

            Log.e("AudioPlayer","recovered from network failure")


        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            super.onCapabilitiesChanged(network, networkCapabilities)
            Log.i("AudioPlayer","onCapabilitiesChanged")
        }

        override fun onLost(network: Network) {
            super.onLost(network)
            Log.i("AudioPlayer","onLost")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            super.onLinkPropertiesChanged(network, linkProperties)

            Log.i("AudioPlayer","onLinkPropertiesChanged")
        }

        override fun onUnavailable() {
            super.onUnavailable()

            Log.i("AudioPlayer","onUnavailable")
        }

        override fun onLosing(network: Network, maxMsToLive: Int) {
            super.onLosing(network, maxMsToLive)
            Log.i("AudioPlayer","onLosing in $maxMsToLive")
        }
    }




    /**
     * Get the station list currently available for streaming. See also getLocalOfflineStationList()
     * and getRemoteOfflineStationList().
     *
     * @return list of stations that can be passed to setActiveStation() and played
     */
    val bookList: List<AudioBook>
        get() {

            // todo: get book list from storage
            return ArrayList()
        }



    /**
     * Add [StateListener] to the player
     *
     * @param stateListener listener to notify on state changes
     */
    fun addStateListener(stateListener: StateListener) {

        mStateListeners.add(stateListener)
    }

    /**
     * Remove previously registered [StateListener] from the player
     *
     * @param stateListener StateListener
     */

    fun removeStateListener(stateListener: StateListener) {

        mStateListeners.remove(stateListener)
    }



    /**
     * Register a new [PlayListener] to receive notice when songs start, elapse, or have
     * their skippability change.
     *
     * @param playListener PlayListener
     */
    fun addPlayListener(playListener: PlayListener) {

        mPlayListeners.add(playListener)
    }

    /**
     * Remove a previously registered [PlayListener] from the player
     *
     * @param playListener PlayListener
     */
    fun removePlayListener(playListener: PlayListener) {

        mPlayListeners.remove(playListener)
    }


    internal fun setNotificationDataListener(nl: NotificationDataListener) {
        mNotificationDataListener = nl
    }




    init {

        // mixing audio player
        mExoAudioPlayer = ExoAudioPlayer(mContext, mixingAudioPlayerEventListener, Looper.getMainLooper())
        mPlayer = mExoAudioPlayer
        mPlayer.volume = 1.0f

        if(Build.VERSION.SDK_INT >= 21)
        {
            networkMonitor  = ConnectionStateMonitor()
            networkMonitor?.enable(mContext)
        }

        // watch for app being foregrounded/backgrounded
        val app = mContext.applicationContext as Application
    }


    fun setPlayer(player:MixingAudioPlayer) {
        Log.d("AudioPlayer","setPlayer")
        stop()
        val tempDuration = currentPlayDuration
        mPlayer = player
        mPlayer.mEventListener = mixingAudioPlayerEventListener

        // TODO: 7/18/2021  add audiofile to player

    }


    fun switchToDefaultPlayer(){
        val tempDuration = currentPlayDuration
        Log.d("AudioPlayer","switchToDefaultPlayer")
        stop()
        mPlayer = mExoAudioPlayer
        mPlayer.mEventListener = mixingAudioPlayerEventListener


        // TODO: 7/18/2021  add audiofile to player
    }



    /**
     * Seek to a new playback position of current track if seeking is allowed on the given file.
     *
     * @param position New position (in seconds)
     */
    fun seek(position: Float) {
       mPlayer.seekTo(position)
    }


    fun play() {

        Log.d("AudioPlayer","Play called")

        if (activeBook == null) {
            Log.e("AudioPlayer","attempting to play book before book is set")
            return
        }


            if (mState != State.PLAYING) {
                if (!disableAudioFocus) {
                    mPlayer.play()
                } else {

                    if (Build.VERSION.SDK_INT >= 26) {
                        val playbackAttributes = AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                                .setAudioAttributes(playbackAttributes)
                                .setAcceptsDelayedFocusGain(true)
                                .setOnAudioFocusChangeListener(afChangeListener)
                                .build()
                        focusRequest?.let {
                            val res = mAudioManager.requestAudioFocus(it)
                            synchronized(focusLock) {
                                when (res) {
                                    AudioManager.AUDIOFOCUS_REQUEST_FAILED -> Log.e("AudioPlayer","unable to being playback - requestAudioFocus AUDIOFOCUS_REQUEST_FAILED ")
                                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> mPlayer.play()
                                    AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> mResumePlaybackOnAudioFocusGain = true
                                    else -> {
                                        // do nothing
                                    }
                                }
                            }


                        }
                    } else {

                        val result = mAudioManager.requestAudioFocus(afChangeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
                        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                            mPlayer.play()
                        } else {
                            Log.e("AudioPlayer","unable to being playback - requestAudioFocus returned $result")
                        }
                    }
                }

                } else {
                    Log.d("AudioPlayer","player already playing, so ignoring play request")
                }


    }


    /**
     *
     * Seek the current station by this no of seconds.
     * @see maxSeekableLengthInSeconds
     * @param seconds Nos of seconds to seek
     */
    fun seekCurrentBookBy(seconds: Float) {
        mPlayer.seekTo(seconds)
    }

    /**
     * Returns max no of seconds that a station can skip, usually between 300 to 700 seconds
     * @return Max no of seconds that can be seeked at the moment
     */
    fun maxSeekableLengthInSeconds(): Float {
        // todo calculate how much the book duration is
        return 0.0f
    }


    /**
     * Request skip on the currently playing track
     */

    fun skip() {

        mPlayer.skip()
    }

    /**
     * Pause music playback
     */

    fun pause() {
        Log.i("AudioPlayer","Pausing player")

        // if player was paused after losing audio focus, make sure we don't
        // auto-restart the player when audio focus is returned
        mResumePlaybackOnAudioFocusGain = false

        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let {
                mAudioManager.abandonAudioFocusRequest(it)
            }
        } else {
            mAudioManager.abandonAudioFocus(afChangeListener)
        }
        mPlayer.pause()


    }

    /**
     * Stop music playback and remove any buffered audio from memory.
     */
    fun stop() {
        pause()
        if(Build.VERSION.SDK_INT >= 21) {
            networkMonitor?.disable(mContext)
        }
        mPlayer.flushAndIncludeCurrent(true)
        state = State.READY_TO_PLAY
    }

    /**
     * Safely Destroys this instance of FeedAudioPlayer and frees up any resources it is
     * using.
     * If you have a reference to this object it should be set to null
     * and a new instance should be created via initialize the next time music is to be played.
     */

    fun destroyInstance() {
        removeAllListeners()
        stop()
        mPlayer.destroy()
    }


    private fun removeAllListeners() {

        mPlayListeners.clear()
        mLikeStatusChangeListener.clear()
        mStateListeners.clear()

    }


    @JvmOverloads
    fun play(audioFiles: List<AudioFile>)
    {


    }

    fun play(book: AudioBook){

        setActiveAudioBook(book)
        play()
    }



    /**
     * This calls [prepareStations] with
     * an empty list of stations and no listener.
     *
     * @see prepareStations
     */


    /**
     * Set volume in relation to system volume
     *
     * @param volume range should be between 0 to 1.0
     */
    fun setVolume(volume: Float) {
        mVolume = volume
        if (volume == mPlayer.volume) {
            return
        }
        mPlayer.volume = volume

    }


    fun setActiveAudioBook(book:AudioBook) {
        activeBook = book;
    }



    // nada

    companion object {
        /**
         *  Turn off audio focus for FeedAudioPlayer
         */
        var disableAudioFocus: Boolean = false

        private const val UPDATE_PERIOD = 10

        private const val EXPORT_CLIENT_ID_PREFIX = "fmcidv1:"

        private fun wrapClientId(clientId: String): String = EXPORT_CLIENT_ID_PREFIX + clientId

        private fun unwrapClientId(exportedClientId: String): String? {
            if (!exportedClientId.startsWith(EXPORT_CLIENT_ID_PREFIX)) {
                return null
            }

            return exportedClientId.substring(EXPORT_CLIENT_ID_PREFIX.length)
        }
    }

}


