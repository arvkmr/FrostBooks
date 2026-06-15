package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.graphics.Bitmap
import android.os.HandlerThread
import android.util.Log
import androidx.core.content.edit
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.krossreg.frostbooksplayer.core.audio.ArtworkLoader
import com.krossreg.frostbooksplayer.core.audio.AudioFocusManager
import com.krossreg.frostbooksplayer.core.audio.ProgressStore
import com.krossreg.frostbooksplayer.core.audio.SleepTimer
import com.krossreg.frostbooksplayer.core.db.AudioFileDao
import com.krossreg.frostbooksplayer.core.db.BookmarkDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

class AudioBookPlayer(
    private val mContext: Context,
    private val bookmarkDao: BookmarkDao? = null,
    private val audioFileDao: AudioFileDao? = null,
    internal val audiobookDao: com.krossreg.frostbooksplayer.core.db.AudiobookDao? = null
) {

    // ── Player infrastructure ────────────────────────────────────────────
    private lateinit var mPlayer: MixingAudioPlayer
    private lateinit var mExoAudioPlayer: ExoAudioPlayer
    private var mCastMixingAudioPlayer: CastMixingAudioPlayer? = null
    private val playerThread = HandlerThread("ExoPlayerThread").apply { start() }
    private val ioScope = CoroutineScope(Dispatchers.IO)

    // ── Collaborators ────────────────────────────────────────────────────
    private val progressStore = ProgressStore(audioFileDao, audiobookDao, ioScope)
    private val sleepTimer = SleepTimer(ioScope) { pause() }
    private val focusManager = AudioFocusManager(
        context = mContext,
        onAudioFocusLoss = { pause() },
        onAudioFocusGain = { play() },
        onVolumeChange = { mPlayer.volume = mVolume * it }
    )
    private val artworkLoader = ArtworkLoader(ioScope) { artWork = it }

    // ── State & listeners ────────────────────────────────────────────────
    private var mVolume = 1f
    private var mState = State.READY_TO_PLAY
    private val mPlayHistory = ArrayList<AudioFile>()
    private val mStateListeners = CopyOnWriteArrayList<StateListener>()
    private val mPlayListeners = CopyOnWriteArrayList<PlayListener>()
    private var mNotificationDataListener: NotificationDataListener? = null

    var artWork: Bitmap? = null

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

    val playHistory: ArrayList<AudioFile>
        get() = mPlayHistory

    var state: State
        get() = mState
        set(value) {
            mState = value
            for (listener in mStateListeners) listener.onStateChanged(value)
        }

    var activeBook: AudioBook? = null
        set(value) {
            field = value
            value?.let { book ->
                book.audioFileList.sortBy { it.index }
                artworkLoader.load(book)

                mContext.getSharedPreferences("kross_books", Context.MODE_PRIVATE).edit {
                    putLong("last_book_id", book.audioBookId)
                }
            } ?: run {
                artWork = null
            }
        }

    // ── Event listener bridge ────────────────────────────────────────────
    private val mixingAudioPlayerEventListener = object : MixingAudioPlayer.EventListener {
        override fun onPlayItemReadyForPlayback(play: AudioFile) {}
        override fun onPlayItemBeganPlayback(play: AudioFile) {
            activeBook?.let { book ->
                val index = book.audioFileList.indexOfFirst { it.path == play.path && it.startTimeMs == play.startTimeMs }
                if (index != -1) {
                    book.currentIndex = index
                    progressStore.persistBookIndex(book.audioBookId, index)
                    progressStore.markPreviousChaptersComplete(book, index)
                    progressStore.persistProgress(play, play.elapsedSeconds, force = true)
                }
            }
            for (listener in mPlayListeners) listener.onBookStarted(play, activeBook!!)
        }
        override fun onPlayItemFinishedPlayback(play: AudioFile, reason: Int, error: Exception?) {
            if (reason == MixingAudioPlayer.PLAY_COMPLETION_REACHED_END) {
                play.elapsedSeconds = play.durationinSecs
                progressStore.persistProgress(play, play.durationinSecs, force = true)

                activeBook?.let { book ->
                    if (ChapterMath.allChaptersFinished(book.audioFileList)) {
                        book.isFinished = true
                        progressStore.updateFinishedStatus(book.audioBookId, true)
                    }
                }

                if (sleepTimer.consumeEndOfChapterFlag()) pause()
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
            progressStore.persistProgress(play, elapsedTime)
        }
        override fun onPlayerStateChanged(playerState: State) {
            state = playerState
        }
    }

    // ── Init ─────────────────────────────────────────────────────────────
    init {
        mExoAudioPlayer = ExoAudioPlayer(mContext, mixingAudioPlayerEventListener, playerThread.looper)
        mPlayer = mExoAudioPlayer

        ioScope.launch {
            try {
                val castContext = CastContext.getSharedInstance(mContext)
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    mCastMixingAudioPlayer = com.krossreg.frostbooksplayer.core.CastMixingAudioPlayer(
                        mContext, castContext, playerThread.looper
                    )
                    mCastMixingAudioPlayer?.mEventListener = mixingAudioPlayerEventListener

                    castContext.sessionManager.addSessionManagerListener(object : SessionManagerListener<CastSession> {
                        override fun onSessionStarted(session: CastSession, sessionId: String) { switchToCastPlayer() }
                        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) { switchToCastPlayer() }
                        override fun onSessionEnded(session: CastSession, error: Int) { switchToDefaultPlayer() }
                        override fun onSessionStarting(session: CastSession) {}
                        override fun onSessionStartFailed(session: CastSession, error: Int) {}
                        override fun onSessionEnding(session: CastSession) {}
                        override fun onSessionResuming(session: CastSession, sessionId: String) {}
                        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
                        override fun onSessionSuspended(session: CastSession, reason: Int) {}
                    }, CastSession::class.java)
                }
            } catch (_: Exception) {}
        }
    }

    // ── Listener management ──────────────────────────────────────────────
    fun addStateListener(listener: StateListener) { mStateListeners.addIfAbsent(listener) }
    fun removeStateListener(listener: StateListener) { mStateListeners.remove(listener) }
    fun addPlayListener(listener: PlayListener) { mPlayListeners.addIfAbsent(listener) }
    fun removePlayListener(listener: PlayListener) { mPlayListeners.remove(listener) }
    internal fun setNotificationDataListener(listener: NotificationDataListener) { mNotificationDataListener = listener }
    fun getCurrentPlayer(): MixingAudioPlayer = mPlayer

    // ── Cast switching ───────────────────────────────────────────────────
    private fun switchToCastPlayer() {
        val castMixingPlayer = mCastMixingAudioPlayer ?: return
        val currentFile = mPlayer.currentPlay
        val currentPos = mPlayer.currentPlayTime
        val isPlaying = mPlayer.state == State.PLAYING
        activeBook?.let { book ->
            val index = currentFile?.let { f -> book.audioFileList.indexOfFirst { it.id == f.id } } ?: 0
            castMixingPlayer.setMediaItems(book.audioFileList, if (index != -1) index else 0, (currentPos * 1000).toLong())
            mPlayer.pause()
            mPlayer = castMixingPlayer
            if (isPlaying) mPlayer.play()
        }
    }

    fun setPlayer(player: MixingAudioPlayer) { mPlayer = player }
    fun switchToDefaultPlayer() { mPlayer = mExoAudioPlayer }

    // ── Playback control ─────────────────────────────────────────────────
    fun seek(totalSeconds: Float) {
        val book = activeBook ?: return
        val result = ChapterMath.seekToChapter(book.audioFileList, totalSeconds) ?: return
        playTrack(result.first, result.second)
    }

    fun play(files: List<AudioFile>) { mPlayer.addAudioAssets(files); play() }
    fun play(book: AudioBook) {
        if (activeBook?.audioBookId == book.audioBookId) { play(); return }
        setBook(book); play()
    }

    fun play() {
        val book = activeBook ?: return
        if (mState == State.PLAYING) { mPlayer.play(); return }
        if (focusManager.disableAudioFocus || focusManager.requestFocus()) {
            // Bump last-activity the moment playback actually starts so this book
            // immediately becomes the "currently listening" item on Home — otherwise
            // a recently-read ebook can keep winning the lastActivity comparison.
            audiobookDao?.let { dao ->
                ioScope.launch { dao.updateLastActivity(book.audioBookId, System.currentTimeMillis()) }
            }
            mPlayer.play()
        }
    }

    fun pause() {
        focusManager.abandonFocus()
        val f = mPlayer.currentPlay
        val t = mPlayer.currentPlayTime
        if (f != null) progressStore.persistProgress(f, t, force = true)
        mPlayer.pause()
    }

    fun stop() {
        val f = mPlayer.currentPlay
        val t = mPlayer.currentPlayTime
        if (f != null) progressStore.persistProgress(f, t, force = true)
        mPlayer.pause()
        state = State.READY_TO_PLAY
    }

    fun destroyInstance() {
        val f = mPlayer.currentPlay
        val t = mPlayer.currentPlayTime
        if (f != null) progressStore.persistProgress(f, t, force = true)
        mPlayer.destroy()
        playerThread.quitSafely()
    }

    fun setBook(book: AudioBook) {
        if (activeBook?.audioBookId == book.audioBookId) return
        activeBook = book
        // Starting a finished book again means a fresh listen: clear the finished
        // flag and rewind progress to the start (in memory + DB) so it shows up in
        // "currently listening" and doesn't resume parked at the very end.
        if (book.isFinished) progressStore.resetBookProgress(book)
        audiobookDao?.let { dao ->
            ioScope.launch { dao.updateLastActivity(book.audioBookId, System.currentTimeMillis()) }
        }
        mPlayer.flushAndIncludeCurrent(true)

        var index = book.currentIndex.coerceIn(0, book.audioFileList.size - 1)
        var position = book.audioFileList.getOrNull(index)?.elapsedSeconds ?: 0f
        val dur = book.audioFileList.getOrNull(index)?.durationinSecs ?: 0f
        if (position >= dur - 2f && dur > 0 && index < book.audioFileList.size - 1) {
            index++; position = 0f
        }
        mPlayer.addAudioAssets(book.audioFileList)
        mPlayer.seekToFile(index)
        if (position >= 0) mPlayer.seekTo(position)
    }

    fun seekCurrentBookBy(seconds: Float) {
        val book = activeBook
        val current = mPlayer.currentPlay
        val newRelative = mPlayer.currentPlayTime + seconds

        // Rewinding past the start of the current chapter should roll back into the
        // previous chapter (important for M4B, where every chapter shares one physical
        // file — a raw negative seek would play prior-chapter audio while the chapter
        // pointer stayed stuck on the current one).
        if (book != null && current != null && newRelative < 0f) {
            val index = book.audioFileList.indexOfFirst {
                it.path == current.path && it.startTimeMs == current.startTimeMs
            }
            if (index > 0) {
                val prev = book.audioFileList[index - 1]
                val target = (prev.durationinSecs + newRelative).coerceAtLeast(0f)
                mPlayer.seekToFile(index - 1)
                mPlayer.seekTo(target)
            } else {
                mPlayer.seekTo(0f)
            }
            return
        }
        mPlayer.seekTo(newRelative)
    }
    fun skip() { mPlayer.skip() }
    fun previous() {
        val book = activeBook ?: return
        val f = mPlayer.currentPlay ?: return
        val index = book.audioFileList.indexOfFirst { it.path == f.path && it.startTimeMs == f.startTimeMs }
        if (index > 0) playTrack(index - 1) else mPlayer.seekTo(0f)
    }

    fun resume(file: AudioFile, position: Float) {
        val book = activeBook ?: return
        val index = book.audioFileList.indexOfFirst { it.path == file.path && it.startTimeMs == file.startTimeMs }
        if (index != -1) { playTrack(index, position) }
        else { mPlayer.flushAndIncludeCurrent(true); mPlayer.addAudioAsset(file); mPlayer.seekTo(position); play() }
    }

    fun resumeRestored(file: AudioFile, position: Float) {
        val book = activeBook ?: return
        val index = book.audioFileList.indexOfFirst { it.path == file.path && it.startTimeMs == file.startTimeMs }
        mPlayer.pause()
        mPlayer.flushAndIncludeCurrent(true)
        mPlayer.addAudioAssets(book.audioFileList)
        if (index != -1) mPlayer.seekToFile(index)
        if (position > 0) mPlayer.seekTo(position) else mPlayer.seekTo(0f)
        state = State.PAUSED
    }

    fun playTrack(index: Int, position: Float = 0f) {
        val book = activeBook ?: return
        if (index < 0 || index >= book.audioFileList.size) return
        mPlayer.seekToFile(index)
        if (position > 0) mPlayer.seekTo(position) else mPlayer.seekTo(0f)
        play()
    }

    fun resumeFromBookmark(bookmark: Bookmark) {
        val book = activeBook ?: return
        val file = if (bookmark.chapterIndex in book.audioFileList.indices) {
            val candidate = book.audioFileList[bookmark.chapterIndex]
            if (candidate.path == bookmark.audioFileId) candidate else null
        } else null
            ?: book.audioFileList.find { it.path == bookmark.audioFileId }
        file?.let { resume(it, bookmark.timestamp) }
    }

    // ── Getters ──────────────────────────────────────────────────────────
    fun getCurrentBook() = activeBook
    fun getCurrentFile() = mPlayer.currentPlay
    fun getCurrentPosition() = mPlayer.currentPlayTime
    fun getCurrentDuration() = mPlayer.currentPlayDuration
    fun isPlaying() = mState == State.PLAYING
    fun isPaused() = mState == State.PAUSED
    fun getPlaybackSpeed() = mPlayer.playbackRate
    fun setPlaybackSpeed(speed: Float) { mPlayer.playbackRate = speed }
    fun setVolume(volume: Float) {
        mVolume = volume
        mPlayer.volume = volume * focusManager.transients()
    }

    fun calculateTotalDuration(book: AudioBook): Float =
        ChapterMath.calculateTotalDuration(book.audioFileList)

    fun calculateTotalElapsed(book: AudioBook, currentFile: AudioFile, chapterElapsed: Float): Float =
        ChapterMath.calculateTotalElapsed(book.audioFileList, currentFile, chapterElapsed)

    // ── Sleep timer (delegate) ───────────────────────────────────────────
    fun setSleepTimer(minutes: Int) = sleepTimer.setTimer(minutes)
    fun setSleepTimerEndOfChapter() = sleepTimer.setEndOfChapter()
    fun cancelSleepTimer() = sleepTimer.cancel()

}
