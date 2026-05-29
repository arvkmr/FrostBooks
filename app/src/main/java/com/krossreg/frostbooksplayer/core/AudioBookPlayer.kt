package com.krossreg.frostbooksplayer.core

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.krossreg.frostbooksplayer.core.db.AudioFileDao
import com.krossreg.frostbooksplayer.core.db.BookmarkDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.content.edit
import java.io.File

class AudioBookPlayer(
    private val mContext: Context,
    private val bookmarkDao: BookmarkDao? = null,
    private val audioFileDao: AudioFileDao? = null,
    private val audiobookDao: com.krossreg.frostbooksplayer.core.db.AudiobookDao? = null
) {

    private lateinit var mPlayer: MixingAudioPlayer
    private lateinit var mExoAudioPlayer: ExoAudioPlayer
    private var mCastMixingAudioPlayer: CastMixingAudioPlayer? = null
    
    private val playerThread = android.os.HandlerThread("ExoPlayerThread").apply { start() }

    private var mLastUpdate = 0f
    private var mVolume = 1f
    private var mTransientVolume = 1f
    private var mResumePlaybackOnAudioFocusGain = false
    private var mState = State.READY_TO_PLAY
    private var mLastPersistTimeMs = 0L

    private val mAudioManager = mContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mPlayHistory = ArrayList<AudioFile>()
    private val ioScope = CoroutineScope(Dispatchers.IO)

    private val mStateListeners = java.util.concurrent.CopyOnWriteArrayList<StateListener>()
    private val mPlayListeners = java.util.concurrent.CopyOnWriteArrayList<PlayListener>()
    private var mNotificationDataListener: NotificationDataListener? = null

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
        get() {
            val book = activeBook ?: return mPlayer.currentPlayTime
            val current = mPlayer.currentPlay ?: return mPlayer.currentPlayTime
            return calculateTotalElapsed(book, current, mPlayer.currentPlayTime)
        }

    val currentPlayDuration: Float
        get() {
            val book = activeBook ?: return mPlayer.currentPlayDuration
            return calculateTotalDuration(book)
        }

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
        set(value) {
            val start = System.currentTimeMillis()
            android.util.Log.d("PERF", "AudioBookPlayer.activeBook setter starting")
            field = value
            // Automatically update artWork when the book changes
            value?.let { book ->
                ioScope.launch {
                    // Ensure file list is sorted by index in background
                    book.audioFileList.sortBy { it.index }
                    
                    val decodedArt: Bitmap? = try {
                        if (book.albumArt != null && book.albumArt!!.isNotEmpty()) {
                            BitmapFactory.decodeByteArray(book.albumArt, 0, book.albumArt!!.size)
                        } else if (book.albumArtURL.isNotEmpty() && !book.albumArtURL.startsWith("http")) {
                            val file = File(book.albumArtURL)
                            if (file.exists()) {
                                // Load with scaling for UI performance
                                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeFile(file.absolutePath, options)
                                options.inSampleSize = calculateInSampleSize(options, 800, 800)
                                options.inJustDecodeBounds = false
                                BitmapFactory.decodeFile(file.absolutePath, options)
                            } else {
                                null
                            }
                        } else {
                            null
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("MINI", "Error in activeBook artwork decoding", e)
                        null
                    }
                    
                    withContext(Dispatchers.Main) {
                        artWork = decodedArt
                        // Notification update is gated by chapter change in Service, but we might 
                        // want to force it if artwork loaded late? 
                        // Service listens to state changes.
                    }
                }
                
                // Persist as last played book
                val sharedPref = mContext.getSharedPreferences("kross_books", Context.MODE_PRIVATE)
                sharedPref.edit {
                    putLong("last_book_id", book.audioBookId) 
                }
                android.util.Log.d("MINI", "activeBook set: ${book.name}, ID: ${book.audioBookId} saved to prefs")
            } ?: run {
                artWork = null
            }
            android.util.Log.d("PERF", "AudioBookPlayer.activeBook setter finished in ${System.currentTimeMillis() - start}ms")
        }

    private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val (height: Int, width: Int) = options.outHeight to options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight: Int = height / 2
            val halfWidth: Int = width / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private var mStopAtEndOfChapter = false

    private val mixingAudioPlayerEventListener = object : MixingAudioPlayer.EventListener {
        override fun onPlayItemReadyForPlayback(play: AudioFile) {}
        override fun onPlayItemBeganPlayback(play: AudioFile) {
            activeBook?.let { book ->
                val index = book.audioFileList.indexOfFirst { it.path == play.path && it.startTimeMs == play.startTimeMs }
                if (index != -1) {
                    book.currentIndex = index
                    persistBookIndex(book.audioBookId, index)
                    markPreviousChaptersComplete(book.audioBookId, index)
                    persistProgress(play, play.elapsedSeconds, force = true)
                }
            }
            for (listener in mPlayListeners) {
                listener.onBookStarted(play, activeBook!!)
            }
        }
        override fun onPlayItemFinishedPlayback(play: AudioFile, reason: Int, error: Exception?) {
            if (reason == MixingAudioPlayer.PLAY_COMPLETION_REACHED_END) {
                // Mark this chapter as finished in-memory and DB
                play.elapsedSeconds = play.durationinSecs
                persistProgress(play, play.durationinSecs, force = true)

                activeBook?.let { book ->
                    val allFinished = book.audioFileList.all { it.elapsedSeconds >= it.durationinSecs - 2 && it.durationinSecs > 0 }
                    if (allFinished) {
                        book.isFinished = true
                        audiobookDao?.let { dao ->
                            ioScope.launch {
                                dao.updateFinishedStatus(book.audioBookId, true)
                            }
                        }
                    }
                }

                if (mStopAtEndOfChapter) {
                    mStopAtEndOfChapter = false
                    pause()
                }
            }
        }
        override fun onPlayFailedToPrepare(play: AudioFile, error: Exception) {}
        override fun onProgressUpdate(play: AudioFile, elapsedTime: Float, duration: Float) {
            play.elapsedSeconds = elapsedTime
            val book = activeBook ?: return
            val totalElapsed = calculateTotalElapsed(book, play, elapsedTime)
            val totalDuration = calculateTotalDuration(book)
            
            for (listener in mPlayListeners) {
                listener.onProgressUpdate(play, book, elapsedTime, duration, totalElapsed, totalDuration)
            }
            persistProgress(play, elapsedTime)
        }
        override fun onPlayerStateChanged(playerState: State) {
            state = playerState
        }
    }

    fun addStateListener(listener: StateListener) {
        mStateListeners.addIfAbsent(listener)
    }

    fun removeStateListener(listener: StateListener) {
        mStateListeners.remove(listener)
    }

    fun addPlayListener(listener: PlayListener) {
        mPlayListeners.addIfAbsent(listener)
    }

    fun removePlayListener(listener: PlayListener) {
        mPlayListeners.remove(listener)
    }

    internal fun setNotificationDataListener(listener: NotificationDataListener) {
        mNotificationDataListener = listener
    }

    fun getCurrentPlayer(): MixingAudioPlayer = mPlayer

    init {
        mExoAudioPlayer = ExoAudioPlayer(mContext, mixingAudioPlayerEventListener, playerThread.looper)
        mPlayer = mExoAudioPlayer

        // Initialize CastContext asynchronously to avoid main-thread blocking on startup
        ioScope.launch {
            try {
                val castContext = CastContext.getSharedInstance(mContext)
                withContext(Dispatchers.Main) {
                    mCastMixingAudioPlayer = CastMixingAudioPlayer(mContext, castContext, playerThread.looper)
                    mCastMixingAudioPlayer?.mEventListener = mixingAudioPlayerEventListener
                    
                    castContext.sessionManager.addSessionManagerListener(object : SessionManagerListener<CastSession> {
                        override fun onSessionStarted(session: CastSession, sessionId: String) {
                            switchToCastPlayer()
                        }
                        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                            switchToCastPlayer()
                        }
                        override fun onSessionEnded(session: CastSession, error: Int) {
                            switchToDefaultPlayer()
                        }
                        override fun onSessionStarting(session: CastSession) {}
                        override fun onSessionStartFailed(session: CastSession, error: Int) {}
                        override fun onSessionEnding(session: CastSession) {}
                        override fun onSessionResuming(session: CastSession, sessionId: String) {}
                        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
                        override fun onSessionSuspended(session: CastSession, reason: Int) {}
                    }, CastSession::class.java)
                }
            } catch (e: Exception) {
                // Cast might not be available or Play Services missing
            }
        }
    }

    private fun switchToCastPlayer() {
        val castMixingPlayer = mCastMixingAudioPlayer ?: return
        
        val currentFile = mPlayer.currentPlay
        val currentPos = mPlayer.currentPlayTime
        val isPlaying = mPlayer.state == State.PLAYING

        Log.d("AudioBookPlayer", "Switching to Cast. Current Pos: $currentPos, Playing: $isPlaying")

        activeBook?.let { book ->
            val index = currentFile?.let { file -> book.audioFileList.indexOfFirst { it.id == file.id } } ?: 0
            val startIndex = if (index != -1) index else 0
            
            castMixingPlayer.setMediaItems(book.audioFileList, startIndex, (currentPos * 1000).toLong())
            
            // Switch the player instance
            mPlayer.pause()
            mPlayer = castMixingPlayer
            
            if (isPlaying) mPlayer.play()
        }
    }

    fun setPlayer(player: MixingAudioPlayer) {
        mPlayer = player
    }

    fun switchToDefaultPlayer() {
        mPlayer = mExoAudioPlayer
    }

    fun seek(totalSeconds: Float) {
        val book = activeBook ?: return
        var remaining = totalSeconds
        for (i in book.audioFileList.indices) {
            val file = book.audioFileList[i]
            if (remaining < file.durationinSecs) {
                playTrack(i, remaining)
                return
            }
            remaining -= file.durationinSecs
        }
        // If it's beyond the last chapter, just go to the end of the last one
        if (book.audioFileList.isNotEmpty()) {
            val lastIndex = book.audioFileList.size - 1
            playTrack(lastIndex, book.audioFileList[lastIndex].durationinSecs)
        }
    }

    fun play(files: List<AudioFile>) {
        mPlayer.addAudioAssets(files)
        play()
    }

    fun setBook(book: AudioBook) {
        android.util.Log.d("MINI", "setBook: ${book.name}, index: ${book.currentIndex}")
        if (activeBook?.audioBookId == book.audioBookId) {
            android.util.Log.d("MINI", "setBook: same book, skipping reload")
            return
        }
        activeBook = book
        // Stamp lastActivity immediately so the home screen's lastPlayed LiveData returns this
        // book right away, before the first onProgressUpdate (which also writes lastActivity).
        // Without this, the DB still shows the previous book as most-recent until playback begins.
        audiobookDao?.let { dao ->
            ioScope.launch { dao.updateLastActivity(book.audioBookId, System.currentTimeMillis()) }
        }
        mPlayer.flushAndIncludeCurrent(true)

        var index = book.currentIndex.coerceIn(0, book.audioFileList.size - 1)
        var position = book.audioFileList.getOrNull(index)?.elapsedSeconds ?: 0f
        
        android.util.Log.d("MINI", "setBook: Target index: $index, position: $position")

        val currentFileDuration = book.audioFileList.getOrNull(index)?.durationinSecs ?: 0f
        if (position >= currentFileDuration - 2f && currentFileDuration > 0) {
            if (index < book.audioFileList.size - 1) {
                index++
                position = 0f
                android.util.Log.d("MINI", "setBook: Advancing to next chapter")
            }
        }

        // Push the ENTIRE book to the native playlist
        mPlayer.addAudioAssets(book.audioFileList)

        // Jump to the correct track
        mPlayer.seekToFile(index)
        if (position >= 0) {
            android.util.Log.d("MINI", "setBook: Seeking to $position")
            mPlayer.seekTo(position)
        }
        // state = State.READY_TO_PLAY // Removed to avoid overriding engine state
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
        android.util.Log.d("MINI", "play() called, current state: $mState")
        if (activeBook == null) return

        // FIX: Prevent the short-circuit. If we are already playing, ensure the
        // underlying MixingAudioPlayer starts the newly queued chapter/track.
        if (mState == State.PLAYING) {
            android.util.Log.d("MINI", "Already in PLAYING state, enforcing engine play")
            mPlayer.play()
            return
        }

        if (disableAudioFocus) {
            mPlayer.play()
        } else {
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

        mPlayer.pause() // Explicitly pause engine
        mPlayer.flushAndIncludeCurrent(true)
        // Push the ENTIRE book to the native playlist
        mPlayer.addAudioAssets(book.audioFileList)

        if (index != -1) {
            mPlayer.seekToFile(index)
        }
        if (position > 0) {
            mPlayer.seekTo(position)
        } else {
            mPlayer.seekTo(0f)
        }
        state = State.PAUSED
    }

    fun playTrack(index: Int, position: Float = 0f) {
        val book = activeBook ?: return
        if (index < 0 || index >= book.audioFileList.size) return

        // NO MORE FLUSH! Simply jump to the index within the native ExoPlayer list.
        // This makes skips and manual chapter selections instantaneous.
        mPlayer.seekToFile(index)
        if (position > 0) {
            mPlayer.seekTo(position)
        } else {
            mPlayer.seekTo(0f) // Start at the beginning of the chapter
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
            persistProgress(currentFile, currentTime, force = true)
        }
        mPlayer.pause()
    }

    fun stop() {
        val currentFile = mPlayer.currentPlay
        val currentTime = mPlayer.currentPlayTime
        if (currentFile != null) {
            persistProgress(currentFile, currentTime, force = true)
        }
        mPlayer.pause()
        state = State.READY_TO_PLAY
    }

    fun destroyInstance() {
        val currentFile = mPlayer.currentPlay
        val currentTime = mPlayer.currentPlayTime
        if (currentFile != null) {
            persistProgress(currentFile, currentTime, force = true)
        }
        mPlayer.destroy()
        playerThread.quitSafely()
    }

    private var mSleepTimerJob: Job? = null
    fun setSleepTimer(minutes: Int) {
        mStopAtEndOfChapter = false
        mSleepTimerJob?.cancel()
        mSleepTimerJob = ioScope.launch {
            delay(minutes * 60 * 1000L)
            withContext(Dispatchers.Main) {
                pause()
            }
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

    private fun persistProgress(file: AudioFile, elapsedTime: Float, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - mLastPersistTimeMs < 5000) {
            return
        }
        mLastPersistTimeMs = now

        audioFileDao?.let { dao ->
            ioScope.launch {
                dao.updateProgress(file.audioBookId, file.path, file.startTimeMs, elapsedTime)
                audiobookDao?.updateLastActivity(file.audioBookId, System.currentTimeMillis())
            }
        }
    }

    fun setVolume(volume: Float) {
        mVolume = volume
        mPlayer.volume = mVolume * mTransientVolume
    }

    fun calculateTotalDuration(book: AudioBook): Float {
        return book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
    }

    fun calculateTotalElapsed(book: AudioBook, currentFile: AudioFile, chapterElapsed: Float): Float {
        val index = book.audioFileList.indexOfFirst { it.path == currentFile.path && it.startTimeMs == currentFile.startTimeMs }
        if (index == -1) return chapterElapsed

        var total = 0f
        for (i in 0 until index) {
            total += book.audioFileList[i].durationinSecs
        }
        total += chapterElapsed
        return total
    }

    private fun markPreviousChaptersComplete(bookId: Long, currentIndex: Int) {
        val book = activeBook ?: return
        if (book.audioBookId != bookId) return

        // Update in-memory state immediately for UI consistency
        for (i in 0 until currentIndex) {
            book.audioFileList.getOrNull(i)?.let { file ->
                file.elapsedSeconds = file.durationinSecs
            }
        }

        audioFileDao?.let { dao ->
            ioScope.launch {
                val updatedEntities = mutableListOf<com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity>()
                val fileEntities = dao.getAudioFilesSync(bookId.toString()).sortedBy { it.index }

                for (i in 0 until currentIndex) {
                    val entity = fileEntities.find { it.index == i } ?: continue
                    if (entity.elapsedSeconds < entity.durationInSecs) {
                        entity.elapsedSeconds = entity.durationInSecs
                        updatedEntities.add(entity)
                    }
                }
                if (updatedEntities.isNotEmpty()) {
                    dao.updateAll(updatedEntities)
                }
            }
        }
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
