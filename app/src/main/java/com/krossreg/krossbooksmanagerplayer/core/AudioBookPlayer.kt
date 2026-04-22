package com.krossreg.krossbooksmanagerplayer.core

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.krossreg.krossbooksmanagerplayer.core.db.AudioFileDao
import com.krossreg.krossbooksmanagerplayer.core.db.BookmarkDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class AudioBookPlayer(
    private val mContext: Context,
    private val bookmarkDao: BookmarkDao? = null,
    private val audioFileDao: AudioFileDao? = null,
    private val audiobookDao: com.krossreg.krossbooksmanagerplayer.core.db.AudiobookDao? = null
) {

    private lateinit var mPlayer: MixingAudioPlayer
    private lateinit var mExoAudioPlayer: ExoAudioPlayer

    private var mLastUpdate = 0f
    private var mVolume = 1f
    private var mTransientVolume = 1f
    private var mResumePlaybackOnAudioFocusGain = false
    private var mState = State.READY_TO_PLAY

    private val mAudioManager = mContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mPlayHistory = ArrayList<AudioFile>()
    private val ioScope = CoroutineScope(Dispatchers.IO)

    private val mStateListeners = ArrayList<StateListener>()
    private val mPlayListeners = ArrayList<PlayListener>()
    private var mNotificationDataListener: NotificationDataListener? = null

    var pendingIntent: PendingIntent? = null
    var notificationStyle: NotificationStyle? = null
    var artWork: Bitmap? = null

    private val afChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                mTransientVolume = 0.2f
                mPlayer.volume = mVolume * mTransientVolume
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                mTransientVolume = 0.2f
                mPlayer.volume = mVolume * mTransientVolume
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                mTransientVolume = 1.0f
                mPlayer.volume = mVolume * mTransientVolume
                if (mResumePlaybackOnAudioFocusGain) {
                    play()
                }
            }
        }
    }

    val currentPlay: AudioFile?
        get() = mPlayer.currentPlay

    val currentPlaybackTime: Float
        get() = mPlayer.currentPlayTime

    val currentPlayDuration: Float
        get() = mPlayer.currentPlayDuration

    private val focusLock = Any()
    private var focusRequest: AudioFocusRequest? = null

    val playHistory: ArrayList<AudioFile>
        get() = mPlayHistory

    var state: State
        get() = mState
        set(value) {
            mState = value
            for (listener in mStateListeners) {
                listener.onStateChanged(value)
            }
        }

    var activeBook: AudioBook? = null

    private var mStopAtEndOfChapter = false

    private val mixingAudioPlayerEventListener = object : MixingAudioPlayer.EventListener {
        override fun onPlayItemReadyForPlayback(play: AudioFile) {}
        override fun onPlayItemBeganPlayback(play: AudioFile) {
            activeBook?.let { book ->
                val index = book.audioFileList.indexOfFirst { it.path == play.path && it.startTimeMs == play.startTimeMs }
                if (index != -1) {
                    book.currentIndex = index
                    persistBookIndex(book.audioBookId, index)
                }
            }
            for (listener in mPlayListeners) {
                listener.onBookStarted(play, activeBook!!)
            }
        }
        override fun onPlayItemFinishedPlayback(play: AudioFile, reason: Int, error: Exception?) {
            if (mStopAtEndOfChapter && reason == MixingAudioPlayer.PLAY_COMPLETION_REACHED_END) {
                mStopAtEndOfChapter = false
                pause()
            }
        }
        override fun onPlayFailedToPrepare(play: AudioFile, error: Exception) {}
        override fun onProgressUpdate(play: AudioFile, elapsedTime: Float, duration: Float) {
            for (listener in mPlayListeners) {
                listener.onProgressUpdate(play, activeBook!!, elapsedTime, duration)
            }
            persistProgress(play, elapsedTime)
        }
        override fun onPlayerStateChanged(playerState: State) {
            state = playerState
        }
    }

    fun addStateListener(listener: StateListener) {
        if (!mStateListeners.contains(listener)) mStateListeners.add(listener)
    }

    fun removeStateListener(listener: StateListener) {
        mStateListeners.remove(listener)
    }

    fun addPlayListener(listener: PlayListener) {
        if (!mPlayListeners.contains(listener)) mPlayListeners.add(listener)
    }

    fun removePlayListener(listener: PlayListener) {
        mPlayListeners.remove(listener)
    }

    internal fun setNotificationDataListener(listener: NotificationDataListener) {
        mNotificationDataListener = listener
    }

    fun getCurrentPlayer(): MixingAudioPlayer = mPlayer

    init {
        mExoAudioPlayer = ExoAudioPlayer(mContext, mixingAudioPlayerEventListener, mContext.mainLooper)
        mPlayer = mExoAudioPlayer
    }

    fun setPlayer(player: MixingAudioPlayer) {
        mPlayer = player
    }

    fun switchToDefaultPlayer() {
        mPlayer = mExoAudioPlayer
    }

    fun seek(position: Float) {
        mPlayer.seekTo(position)
    }

    fun play(files: List<AudioFile>) {
        mPlayer.addAudioAssets(files)
        play()
    }

    fun setBook(book: AudioBook) {
        if (activeBook?.audioBookId == book.audioBookId) {
            return
        }
        
        activeBook = book
        mPlayer.flushAndIncludeCurrent(true)
        
        // Find the first file that is not finished (or the saved currentIndex)
        var index = book.currentIndex.coerceIn(0, book.audioFileList.size - 1)
        var position = book.audioFileList.getOrNull(index)?.elapsedSeconds ?: 0f
        
        // If the current file is finished, try the next one
        val currentFileDuration = book.audioFileList.getOrNull(index)?.durationinSecs ?: 0f
        if (position >= currentFileDuration - 2f && currentFileDuration > 0) {
            if (index < book.audioFileList.size - 1) {
                index++
                position = 0f
            }
        }
        
        // Prepare tracks but don't call play()
        val remainingFiles = book.audioFileList.subList(index, book.audioFileList.size)
        mPlayer.addAudioAssets(remainingFiles)
        if (position > 0) {
            mPlayer.seekTo(position)
        }
        state = State.READY_TO_PLAY
    }

    fun play(book: AudioBook) {
        if (activeBook?.audioBookId == book.audioBookId) {
            play()
            return
        }
        
        setBook(book)
        play()
    }

    fun play() {
        if (activeBook == null) return
        if (mState == State.PLAYING) return

        if (disableAudioFocus) {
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
                            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> mPlayer.play()
                            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> mResumePlaybackOnAudioFocusGain = true
                        }
                    }
                }
            } else {
                val result = mAudioManager.requestAudioFocus(afChangeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    mPlayer.play()
                }
            }
        }
    }

    fun seekCurrentBookBy(seconds: Float) {
        val currentPosition = mPlayer.currentPlayTime
        mPlayer.seekTo(currentPosition + seconds)
    }

    fun skip() {
        mPlayer.skip()
    }

    fun previous() {
        val book = activeBook ?: return
        val currentFile = mPlayer.currentPlay ?: return
        val index = book.audioFileList.indexOfFirst { it.path == currentFile.path && it.startTimeMs == currentFile.startTimeMs }
        if (index > 0) {
            playTrack(index - 1)
        } else {
            mPlayer.seekTo(0f)
        }
    }

    fun resume(file: AudioFile, position: Float) {
        val book = activeBook ?: return
        val index = book.audioFileList.indexOfFirst { it.path == file.path && it.startTimeMs == file.startTimeMs }
        if (index != -1) {
            playTrack(index, position)
        } else {
            mPlayer.flushAndIncludeCurrent(true)
            mPlayer.addAudioAsset(file)
            mPlayer.seekTo(position)
            play()
        }
    }

    fun resumeRestored(file: AudioFile, position: Float) {
        val book = activeBook ?: return
        val index = book.audioFileList.indexOfFirst { it.path == file.path && it.startTimeMs == file.startTimeMs }
        
        mPlayer.flushAndIncludeCurrent(true)
        if (index != -1) {
            val remainingFiles = book.audioFileList.subList(index, book.audioFileList.size)
            mPlayer.addAudioAssets(remainingFiles)
        } else {
            mPlayer.addAudioAsset(file)
        }
        
        if (position > 0) {
            mPlayer.seekTo(position)
        }
        state = State.PAUSED
    }

    fun playTrack(index: Int, position: Float = 0f) {
        val book = activeBook ?: return
        if (index < 0 || index >= book.audioFileList.size) return
        
        mPlayer.flushAndIncludeCurrent(true)
        val remainingFiles = book.audioFileList.subList(index, book.audioFileList.size)
        mPlayer.addAudioAssets(remainingFiles)
        if (position > 0) {
            mPlayer.seekTo(position)
        }
        play()
    }

    fun getCurrentBook() = activeBook
    fun getCurrentFile() = mPlayer.currentPlay
    fun getCurrentPosition() = mPlayer.currentPlayTime
    fun getCurrentDuration() = mPlayer.currentPlayDuration
    fun isPlaying() = mState == State.PLAYING
    fun isPaused() = mState == State.PAUSED
    fun getPlaybackSpeed() = mPlayer.playbackRate
    fun setPlaybackSpeed(speed: Float) {
        mPlayer.playbackRate = speed
    }

    fun pause() {
        mResumePlaybackOnAudioFocusGain = false
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let { mAudioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            mAudioManager.abandonAudioFocus(afChangeListener)
        }
        val currentFile = mPlayer.currentPlay
        val currentTime = mPlayer.currentPlayTime
        if (currentFile != null) {
            persistProgress(currentFile, currentTime)
        }
        mPlayer.pause()
    }

    fun stop() {
        mPlayer.pause()
        state = State.READY_TO_PLAY
    }

    fun destroyInstance() {
        mPlayer.destroy()
    }

    private var mSleepTimerJob: Job? = null
    fun setSleepTimer(minutes: Int) {
        mStopAtEndOfChapter = false
        mSleepTimerJob?.cancel()
        mSleepTimerJob = ioScope.launch {
            delay(minutes * 60 * 1000L)
            pause()
        }
    }

    fun setSleepTimerEndOfChapter() {
        mSleepTimerJob?.cancel()
        mStopAtEndOfChapter = true
    }

    fun cancelSleepTimer() {
        mSleepTimerJob?.cancel()
        mStopAtEndOfChapter = false
    }

    private fun persistBookIndex(bookId: Long, index: Int) {
        audiobookDao?.let { dao ->
            ioScope.launch {
                dao.getAudioBookSync(bookId)?.book?.let {
                    it.currentIndex = index
                    dao.update(it)
                }
            }
        }
    }

    private fun persistProgress(file: AudioFile, elapsedTime: Float) {
        audioFileDao?.let { dao ->
            ioScope.launch {
                val files = dao.getAudioFilesSync(file.audioBookId.toString())
                val fileEntity = files.find { it.path == file.path && it.startTimeMs == file.startTimeMs }
                fileEntity?.let {
                    it.elapsedSeconds = elapsedTime
                    dao.update(it)
                }
            }
        }
    }

    fun setVolume(volume: Float) {
        mVolume = volume
        mPlayer.volume = mVolume * mTransientVolume
    }

    fun resumeFromBookmark(bookmark: Bookmark) {
        val book = activeBook ?: return
        
        // Use chapterIndex first for precision (especially with multi-chapter single files)
        val file = if (bookmark.chapterIndex >= 0 && bookmark.chapterIndex < book.audioFileList.size) {
            val candidate = book.audioFileList[bookmark.chapterIndex]
            if (candidate.path == bookmark.audioFileId) candidate else null
        } else {
            null
        } ?: book.audioFileList.find { it.path == bookmark.audioFileId }

        file?.let {
            resume(it, bookmark.timestamp)
        }
    }

    companion object {
        var disableAudioFocus: Boolean = false
    }
}
