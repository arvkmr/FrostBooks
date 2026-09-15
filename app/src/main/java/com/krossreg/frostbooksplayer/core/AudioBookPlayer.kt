package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.graphics.Bitmap
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.krossreg.frostbooksplayer.core.audio.ArtworkLoader
import com.krossreg.frostbooksplayer.core.audio.AudioFocusManager
import com.krossreg.frostbooksplayer.core.audio.ProgressStore
import com.krossreg.frostbooksplayer.core.audio.SleepTimer
import com.krossreg.frostbooksplayer.core.statistics.ActivityTracker
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import com.krossreg.frostbooksplayer.core.db.AudioFileDao
import com.krossreg.frostbooksplayer.core.db.BookmarkDao
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.AutoRewind
import com.krossreg.frostbooksplayer.core.objects.Bookmark
import com.krossreg.frostbooksplayer.core.objects.ChapterMath
import com.krossreg.frostbooksplayer.core.objects.ChapterNavigation
import com.krossreg.frostbooksplayer.core.objects.MixingAudioPlayer
import com.krossreg.frostbooksplayer.core.objects.PlayListener
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.objects.StateListener
import com.krossreg.frostbooksplayer.core.playback.PlaybackManifest
import java.util.LinkedList
import com.vmichalak.sonoscontroller.SonosDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

class AudioBookPlayer(
    private val mContext: Context,
    private val bookmarkDao: BookmarkDao? = null,
    private val audioFileDao: AudioFileDao? = null,
    internal val audiobookDao: com.krossreg.frostbooksplayer.core.db.AudiobookDao? = null,
    @Volatile private var readingActivitySyncCoordinator: ReadingActivitySyncCoordinator? = null
) {

    companion object {
        // Shared tag for all Cast hand-off logging so it can be grepped in one go.
        private const val CAST_TAG = "CASTDBG"
        private const val PREF_SKIP_SILENCE = "skip_silence"
        private const val PREF_SKIP_SILENCE_MINIMUM_SECONDS = "skip_silence_minimum_seconds"
        private const val PREF_AUTO_REWIND = "auto_rewind"
        private const val DEFAULT_SKIP_SILENCE_MINIMUM_SECONDS = 2
        private const val MIN_SKIP_SILENCE_MINIMUM_SECONDS = 1
        private const val MAX_SKIP_SILENCE_MINIMUM_SECONDS = 10
    }

    // ── Player infrastructure ────────────────────────────────────────────
    private lateinit var mPlayer: MixingAudioPlayer
    private lateinit var mExoAudioPlayer: ExoAudioPlayer
    private var mCastMixingAudioPlayer: CastMixingAudioPlayer? = null
    private var mSonosMixingAudioPlayer: SonosMixingAudioPlayer? = null
    @Volatile private var externalOutputChangedListener: ((Boolean) -> Unit)? = null
    private val playerThread = HandlerThread("ExoPlayerThread").apply { start() }
    private val ioScope = CoroutineScope(Dispatchers.IO)
    private val activityTracker = ActivityTracker.get(mContext)

    // ── Collaborators ────────────────────────────────────────────────────
    private val progressStore = ProgressStore(audioFileDao, audiobookDao, ioScope)
    private val sleepTimer = SleepTimer(
        scope = ioScope,
        onTimerExpired = {
            pause()
            // Restore full volume so the next playback isn't silent after a fade-out.
            mSleepFadeFactor = 1f
            applyVolume()
        },
        onFadeVolume = { factor ->
            mSleepFadeFactor = factor
            applyVolume()
        },
    )
    private val focusManager = AudioFocusManager(
        context = mContext,
        onAudioFocusLoss = { pause() },
        onAudioFocusGain = { play() },
        onVolumeChange = { applyVolume() }
    )
    private val artworkLoader = ArtworkLoader(ioScope) { artWork = it }

    // ── State & listeners ────────────────────────────────────────────────
    private val recoveryStore = PlaybackRecoveryStore(mContext)
    private var lastRecoverySave = 0L
    private var mVolume = 1f
    private var skipSilenceEnabled = mContext
        .getSharedPreferences(mContext.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        .getBoolean(PREF_SKIP_SILENCE, false)
    private var skipSilenceMinimumDurationSeconds = mContext
        .getSharedPreferences(mContext.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        .getInt(PREF_SKIP_SILENCE_MINIMUM_SECONDS, DEFAULT_SKIP_SILENCE_MINIMUM_SECONDS)
        .coerceIn(MIN_SKIP_SILENCE_MINIMUM_SECONDS, MAX_SKIP_SILENCE_MINIMUM_SECONDS)
    private var autoRewindEnabled = mContext
        .getSharedPreferences(mContext.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        .getBoolean(PREF_AUTO_REWIND, true)
    private var pausedAtElapsedRealtime: Long? = null
    // Sleep-timer fade multiplier, applied on top of mVolume and audio-focus ducking.
    private var mSleepFadeFactor = 1f
    /**
     * The user's requested transport state. Engine states are asynchronous and can briefly be
     * stale (or report STALLED while preparing), so they must never be used as permission to
     * restart playback while rebuilding a queue or recreating the UI after rotation.
     */
    @Volatile
    private var playbackRequested = false
    private var mState = State.READY_TO_PLAY
    private val mPlayHistory = ArrayList<AudioFile>()
    private val mStateListeners = CopyOnWriteArrayList<StateListener>()
    private val mPlayListeners = CopyOnWriteArrayList<PlayListener>()
    private var audiobookActivityActive = false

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
            return ChapterMath.calculateEffectiveTotalDuration(
                book.audioFileList,
                mPlayer.currentPlay,
                mPlayer.currentPlayDuration,
            )
        }

    val playHistory: ArrayList<AudioFile>
        get() = mPlayHistory

    var state: State
        get() = if (!playbackRequested && (mState == State.PLAYING || mState == State.STALLED)) {
            State.PAUSED
        } else {
            mState
        }
        set(value) {
            mState = value
            val observableState = state
            for (listener in mStateListeners) listener.onStateChanged(observableState)
        }

    // Backing field for activeBook — allows restoreActiveBook() to set it
    // without bumping lastActivity (cold-start state recovery isn't a user action).
    @Volatile
    private var _activeBook: AudioBook? = null

    var activeBook: AudioBook?
        get() = _activeBook
        set(value) {
            _activeBook = value
            value?.let { book ->
                book.audioFileList.sortBy { it.index }
                artWork = null
                artworkLoader.load(book)
            } ?: run {
                artworkLoader.clear()
            }
        }

    /**
     * Sets [activeBook] for cold-start state recovery **without** bumping
     * [lastActivity]. Restoring a previously-playing book isn't a new user
     * action — it must not overwrite the [lastActivity] of a book or ebook
     * the user opened more recently.
     */
    fun restoreActiveBook(book: AudioBook) {
        _activeBook = book
        book.audioFileList.sortBy { it.index }
        artWork = null
        artworkLoader.load(book)
    }

    /** The player may be created by a widget/service before Hilt builds the app graph. */
    fun attachReadingActivitySyncCoordinator(coordinator: ReadingActivitySyncCoordinator) {
        readingActivitySyncCoordinator = coordinator
    }

    private fun activeLayoutFile(play: AudioFile): AudioFile? {
        val book = activeBook ?: return null
        // Reject callbacks from a queue that belonged to a previously selected
        // book. This can happen while ExoPlayer finishes processing its old
        // timeline on its own looper after the UI has selected another book.
        if (play.audioBookId != book.audioBookId) return null
        val candidate = book.audioFileList.firstOrNull {
            it.path == play.path && it.startTimeMs == play.startTimeMs
        } ?: return null
        return candidate.takeIf {
            it === play || ChapterMath.representsSameChapter(it, play)
        }
    }

    // ── Event listener bridge ────────────────────────────────────────────
    private val mixingAudioPlayerEventListener = object : MixingAudioPlayer.EventListener {
        override fun onPlayItemReadyForPlayback(play: AudioFile) {}
        override fun onPlayItemBeganPlayback(play: AudioFile) {
            val book = activeBook ?: return
            val activeFile = activeLayoutFile(play) ?: return
            val index = book.audioFileList.indexOf(activeFile)
            if (index == -1) return
            book.currentIndex = index
            progressStore.persistBookIndex(book.audioBookId, index)
            progressStore.markPreviousChaptersComplete(book, index)
            progressStore.persistProgress(activeFile, activeFile.elapsedSeconds, force = true)
            for (listener in mPlayListeners) listener.onBookStarted(activeFile, book)
        }
        override fun onPlayItemFinishedPlayback(play: AudioFile, reason: Int, error: Exception?) {
            if (error != null) recoveryStore.clear()
            if (reason == MixingAudioPlayer.PLAY_COMPLETION_REACHED_END) {
                val activeFile = activeLayoutFile(play) ?: return
                activeFile.elapsedSeconds = activeFile.durationinSecs
                progressStore.persistProgress(activeFile, activeFile.durationinSecs, force = true)

                activeBook?.let { book ->
                    if (ChapterMath.allChaptersFinished(book.audioFileList)) {
                        recoveryStore.clear()
                        book.isFinished = true
                        progressStore.updateFinishedStatus(book.audioBookId, true)
                        readingActivitySyncCoordinator?.recordFinished(book)
                    }
                }

                if (sleepTimer.consumeEndOfChapterFlag()) {
                    pause()
                    // Queue full volume after pause so the next resume is audible.
                    resetSleepFade()
                }
            }
        }
        override fun onPlayFailedToPrepare(play: AudioFile, error: Exception) { recoveryStore.clear() }
        override fun onProgressUpdate(play: AudioFile, elapsedTime: Float, duration: Float) {
            val book = activeBook ?: return
            val activeFile = activeLayoutFile(play) ?: return
            activeFile.elapsedSeconds = elapsedTime
            val chapterDuration = activeFile.durationinSecs
                .takeIf { it.isFinite() && it > 0F }
                ?: duration
            val totalDuration = ChapterMath.calculateEffectiveTotalDuration(
                book.audioFileList,
                activeFile,
                chapterDuration,
            )

            // Some single-chapter M4Bs scan with a zero duration even though
            // Media3 resolves it during playback. Heal the in-memory and Room
            // values once so every progress surface uses the same duration.
            val soleChapter = book.audioFileList.singleOrNull()
            if (
                soleChapter != null &&
                (!soleChapter.durationinSecs.isFinite() || soleChapter.durationinSecs <= 0f) &&
                totalDuration.isFinite() &&
                totalDuration > 0f
            ) {
                soleChapter.durationinSecs = totalDuration
                activeFile.durationinSecs = totalDuration
                progressStore.persistDuration(soleChapter, totalDuration)
            }

            sleepTimer.onPlaybackProgress(elapsedTime, chapterDuration)
            val totalElapsed = calculateTotalElapsed(book, activeFile, elapsedTime)
            for (listener in mPlayListeners) {
                listener.onProgressUpdate(
                    activeFile,
                    book,
                    elapsedTime,
                    chapterDuration,
                    totalElapsed,
                    totalDuration,
                )
            }
            progressStore.persistProgress(activeFile, elapsedTime)
            val now = System.currentTimeMillis()
            if (isPlaying() && !book.isFinished && !isExternalOutputActive() && !isSleepTimerActive && now - lastRecoverySave >= 5_000) {
                lastRecoverySave = now
                recoveryStore.save(PlaybackRecoveryStore.Checkpoint(
                    book.audioBookId, book.audioFileList.indexOf(activeFile), elapsedTime, now
                ))
            }
        }
        override fun onPlayerStateChanged(playerState: State) {
            state = playerState
            if (playerState == State.PLAYING) {
                activeBook?.let { book ->
                    if (audiobookActivityActive) return@let
                    audiobookActivityActive = true
                    activityTracker.start(
                        ActivityTracker.CHANNEL_AUDIOBOOK,
                        ActivityTypes.AUDIOBOOK,
                        book.audioBookId,
                        mPlayer.playbackRate
                    )
                    readingActivitySyncCoordinator?.recordActivityStarted(book, ActivityTracker.CHANNEL_AUDIOBOOK)
                }
            } else {
                stopAudiobookActivity()
            }
        }
    }

    // ── Init ─────────────────────────────────────────────────────────────
    init {
        mExoAudioPlayer = ExoAudioPlayer(
            mContext,
            mixingAudioPlayerEventListener,
            playerThread.looper,
            skipSilenceMinimumDurationSeconds,
        )
        mExoAudioPlayer.setSkipSilenceEnabled(skipSilenceEnabled)
        mPlayer = mExoAudioPlayer

        // CastContext.getSharedInstance() MUST run on the main thread (it throws
        // off-main), so set Cast up there rather than on an IO coroutine.
        android.os.Handler(android.os.Looper.getMainLooper()).post { ensureCastInitialized() }
    }

    // ── Cast initialization ──────────────────────────────────────────────
    @Volatile private var castInitialized = false

    /**
     * Set once playback has been handed back to the phone after a Cast failure.
     * The receiver keeps playing its queue on its own after the sender session
     * dies, so if the framework later reconnects/resumes a session (resumeSavedSession
     * restores it when Wi-Fi returns), the session callbacks must stop the receiver
     * instead of re-handing off. Cleared when the user explicitly picks a Cast
     * device again (see [onCastUserInitiated]).
     */
    @Volatile private var castAbandoned = false

    /**
     * Ends any live Cast session and stops the receiver's media playback.
     * Best-effort: a no-op when the session is already gone (e.g. a network drop
     * tore it down). Must be called on the main thread.
     */
    private fun stopCastSession() {
        try {
            CastContext.getSharedInstance(mContext).sessionManager.endCurrentSession(true)
        } catch (e: Exception) {
            Log.w(CAST_TAG, "Could not end Cast session", e)
        }
    }

    /** The user explicitly picked a Cast device — a fresh hand-off is intended,
     *  so a previously abandoned session must not be auto-stopped. */
    fun onCastUserInitiated() {
        castAbandoned = false
    }

    private val castSessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            if (castAbandoned) {
                // A session reappeared after we abandoned Cast (e.g. GMS restored
                // the saved session when Wi-Fi returned). The receiver kept playing
                // its queue on its own — stop it rather than re-handing off.
                Log.w(CAST_TAG, "onSessionStarted after abandonment — stopping session")
                stopCastSession()
                return
            }
            Log.d(CAST_TAG, "onSessionStarted id=$sessionId"); switchToCastPlayer()
        }
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            if (castAbandoned) {
                Log.w(CAST_TAG, "onSessionResumed after abandonment — stopping session")
                stopCastSession()
                return
            }
            Log.d(CAST_TAG, "onSessionResumed wasSuspended=$wasSuspended"); switchToCastPlayer()
        }
        override fun onSessionEnded(session: CastSession, error: Int) {
            val mappedReason = runCatching {
                CastContext.getSharedInstance(mContext)
                    .getCastReasonCodeForCastStatusCode(error)
            }.getOrNull()
            Log.w(CAST_TAG, "onSessionEnded status=$error mappedReason=$mappedReason")
            if (mPlayer === mCastMixingAudioPlayer) {
                // Only a clean, user-initiated session end (error == SUCCESS, e.g.
                // the user disconnects from the Cast dialog) hands playback back to
                // the phone. A session that died with an error (network abort,
                // receiver unreachable — the "Software caused connection abort" in
                // the CastSocket logs) must NOT auto-start local audio: the user
                // asked for cast playback to pause in that case. The position is
                // restored so playback can be resumed manually. The resume path is
                // also guarded against Android's background-FGS restriction.
                switchBackFromCast(
                    "Cast session ended (status=$error, reason=$mappedReason)",
                    resumeLocally = error == CastStatusCodes.SUCCESS,
                )
            } else {
                // A Cast session ended while we weren't casting to it (e.g. the
                // Sonos hand-off race). Make sure its receiver isn't left playing
                // on its own.
                stopCastSession()
                switchToDefaultPlayer()
            }
        }
        override fun onSessionStarting(session: CastSession) { Log.d(CAST_TAG, "onSessionStarting") }
        override fun onSessionStartFailed(session: CastSession, error: Int) { Log.w(CAST_TAG, "onSessionStartFailed error=$error") }
        override fun onSessionEnding(session: CastSession) { Log.d(CAST_TAG, "onSessionEnding") }
        override fun onSessionResuming(session: CastSession, sessionId: String) { Log.d(CAST_TAG, "onSessionResuming") }
        override fun onSessionResumeFailed(session: CastSession, error: Int) { Log.w(CAST_TAG, "onSessionResumeFailed error=$error") }
        override fun onSessionSuspended(session: CastSession, reason: Int) { Log.d(CAST_TAG, "onSessionSuspended reason=$reason") }
    }

    /**
     * Idempotently initialize CastContext, the [CastMixingAudioPlayer] wrapper, and
     * the [SessionManagerListener]. **Must be called on the main thread** — the
     * underlying `CastContext.getSharedInstance()` throws off-main, which previously
     * happened silently (it was on an IO coroutine), so the session listener never
     * registered and `onSessionStarted` never fired. Call this before any Cast
     * session can start (app init, opening the device dialog, and before selecting
     * a route).
     */
    fun ensureCastInitialized() {
        if (castInitialized) return
        try {
            val castContext = CastContext.getSharedInstance(mContext)
            if (mCastMixingAudioPlayer == null) {
                mCastMixingAudioPlayer = com.krossreg.frostbooksplayer.core.CastMixingAudioPlayer(
                    mContext, castContext, playerThread.looper
                ).also { it.mEventListener = mixingAudioPlayerEventListener }
            }
            castContext.sessionManager.addSessionManagerListener(castSessionListener, CastSession::class.java)
            castInitialized = true
            Log.d(CAST_TAG, "Cast initialized + session listener registered")
        } catch (e: Exception) {
            Log.w(CAST_TAG, "ensureCastInitialized failed", e)
        }
    }

    // ── Listener management ──────────────────────────────────────────────
    fun addStateListener(listener: StateListener) { mStateListeners.addIfAbsent(listener) }
    fun removeStateListener(listener: StateListener) { mStateListeners.remove(listener) }
    fun addPlayListener(listener: PlayListener) { mPlayListeners.addIfAbsent(listener) }
    fun removePlayListener(listener: PlayListener) { mPlayListeners.remove(listener) }
    fun getCurrentPlayer(): MixingAudioPlayer = mPlayer
    /** The Media3 service always publishes the phone player's session, even when
     *  [mPlayer] temporarily points at a remote Cast/Sonos controller. */
    internal fun getLocalPlayer(): ExoAudioPlayer = mExoAudioPlayer

    fun isExternalOutputActive(): Boolean =
        mPlayer === mCastMixingAudioPlayer || mPlayer === mSonosMixingAudioPlayer

    fun attachExternalOutputChangedListener(listener: (Boolean) -> Unit) {
        externalOutputChangedListener = listener
    }

    // ── Cast switching ───────────────────────────────────────────────────
    private fun switchToCastPlayer() {
        recoveryStore.clear()
        val castMixingPlayer = mCastMixingAudioPlayer
        if (castMixingPlayer == null) { Log.w(CAST_TAG, "switchToCastPlayer: cast player not ready"); return }
        if (mPlayer === castMixingPlayer) { Log.d(CAST_TAG, "switchToCastPlayer: already handed off"); return }
        Log.d(CAST_TAG, "switchToCastPlayer: handing off (activeBook=${activeBook?.name})")
        // Audio plays on the remote device, so phone audio-focus changes (calls,
        // notifications, other apps) must not pause/duck it. Release any focus the
        // local player held and ignore focus for the rest of the cast session.
        focusManager.disableAudioFocus = true
        focusManager.abandonFocus()
        // Ensure the embedded LAN media server is running so the Chromecast has a
        // URL to fetch (it can't read the phone's local content:// files). Guarded
        // so a service-start hiccup can never abort the Cast hand-off itself.
        try { com.krossreg.frostbooksplayer.PlayerInstance.startService() } catch (_: Exception) {}
        // One remote at a time: hand off from any active Sonos session.
        val previousSonos = mSonosMixingAudioPlayer
        val currentFile = mPlayer.currentPlay
        val currentPos = mPlayer.currentPlayTime
        val shouldContinuePlaying = playbackRequested
        castMixingPlayer.onConnectionLost = {
            // The receiver could not fetch the phone-hosted stream — a failure,
            // not a user action. Pause instead of auto-resuming local playback.
            switchBackFromCast("Cast receiver media connection failed", resumeLocally = false)
        }
        // Re-attach the event listener: switchBackFromCast() detaches it so a
        // dead remote timeline can't keep feeding progress into the local UI.
        castMixingPlayer.mEventListener = mixingAudioPlayerEventListener
        activeBook?.let { book ->
            val index = currentFile?.let { f -> book.audioFileList.indexOfFirst { it.id == f.id } } ?: 0
            // A saved Cast session can resume in PLAYING during Activity recreation.
            // Apply the user's transport intent before loading anything so a paused
            // rotation cannot inherit the receiver's stale playWhenReady state.
            if (!shouldContinuePlaying) castMixingPlayer.pause()
            castMixingPlayer.setMediaItems(book.audioFileList, if (index != -1) index else 0, (currentPos * 1000).toLong())
            // Publish the remote player before pausing ExoPlayer. Its pause callback
            // also drives Media3's notification update; observers must already see
            // the Cast session so they keep the streaming service in the foreground.
            mPlayer = castMixingPlayer
            mExoAudioPlayer.pause()
            if (shouldContinuePlaying) mPlayer.play()
        }
        previousSonos?.let { it.destroy(); mSonosMixingAudioPlayer = null }
        externalOutputChangedListener?.invoke(true)
    }

    /** Return to local playback when a Cast receiver cannot fetch the phone-hosted
     * media stream. This prevents a failed hand-off from leaving the app stalled
     * after its local player has already been paused.
     *
     * [resumeLocally] is true only for user-initiated disconnects (the app's
     * device picker or the Cast dialog). Failure paths pass false: the position is
     * restored but playback stays paused, and Media3's unguarded
     * a forbidden foreground-service restart can never be hit from the background. */
    private fun switchBackFromCast(reason: String = "Cast disconnected", resumeLocally: Boolean = true) {
        val cast = mCastMixingAudioPlayer ?: return
        if (mPlayer !== cast) return

        val currentFile = cast.currentPlay
        val currentPos = cast.currentPlayTime
        val shouldResume = resumeLocally && playbackRequested && cast.shouldResumeAfterDisconnect
        Log.w(
            CAST_TAG,
            "$reason; restoring local chapter=${currentFile?.index} " +
                "position=${"%.2f".format(currentPos)}s resume=$shouldResume state=${cast.state}",
        )

        // Persist the receiver's last known position before changing players. The
        // old session-ended path merely replaced mPlayer, leaving both ExoPlayer
        // and Room parked at the position where the original hand-off began.
        currentFile?.let { file ->
            file.elapsedSeconds = currentPos
            progressStore.persistProgress(file, currentPos, force = true)
            activeBook?.let { book ->
                val index = book.audioFileList.indexOfFirst { it.id == file.id }
                if (index >= 0) {
                    book.currentIndex = index
                    progressStore.persistBookIndex(book.audioBookId, index)
                }
            }
        }

        cast.pause()
        // Detach the Cast player's event listener: its 500 ms progress poll keeps
        // running (the instance is reused for future hand-offs) and would otherwise
        // keep reporting the frozen remote position into AudioBookPlayer — fighting
        // the live local player and making the progress bar oscillate between the
        // two sources (and re-persisting the stale position to Room).
        cast.mEventListener = null
        // Incomplete-teardown guard: the receiver keeps its queue and continues
        // playing on its own (even auto-advancing chapters) after the sender
        // session dies. Stop it now if it is still reachable; if the session comes
        // back later (Wi-Fi reconnect + resumeSavedSession), the abandoned flag
        // makes onSessionStarted/onSessionResumed stop it instead of re-handing off.
        stopCastSession()
        castAbandoned = true
        focusManager.disableAudioFocus = false
        mPlayer = mExoAudioPlayer
        activeBook?.let { book ->
            if (currentFile != null) {
                val index = book.audioFileList.indexOfFirst { it.id == currentFile.id }
                mExoAudioPlayer.seekToFile(if (index != -1) index else 0)
                mExoAudioPlayer.seekTo(currentPos)
            }
        }
        if (shouldResume) {
            // Ensure the media service is running before playback starts (see the
            // KDoc above). In the normal cast case it already is — it hosts the
            // LAN stream — so this is a no-op.
            if (com.krossreg.frostbooksplayer.PlayerInstance.startForegroundPlaybackService()) {
                // Force play() through the normal audio-focus path rather than
                // retaining the stale remote PLAYING state from the failed Cast
                // hand-off.
                state = State.READY_TO_PLAY
                play()
            } else {
                // Android refused the background service start — stay paused
                // instead of crashing the process.
                playbackRequested = false
                state = State.PAUSED
            }
        } else {
            // Position is restored above; stay paused so a failed hand-off never
            // starts local audio on its own.
            playbackRequested = false
            state = State.PAUSED
        }
        externalOutputChangedListener?.invoke(false)
    }

    /**
     * Hand off to a Cast session that is *already* connected. The normal path relies
     * on [SessionManagerListener.onSessionStarted] firing when a route is selected,
     * but that doesn't happen when:
     *  - the target route is already the selected route (MediaRouter ignores the
     *    `selectRoute()` call — "Ignoring attempt to select selected route"), or
     *  - a saved session resumed at startup before our listener finished registering.
     * In both cases the user tapping the device should still start casting, so attach
     * to the live session directly.
     *
     * @return true if a connected Cast session was found and playback handed off.
     */
    fun attachToCurrentCastSession(): Boolean {
        return try {
            ensureCastInitialized() // guarantees the session listener is registered
            val session = CastContext.getSharedInstance(mContext)
                .sessionManager.currentCastSession
            Log.d(CAST_TAG, "attachToCurrentCastSession: session=$session connected=${session?.isConnected}")
            if (session != null && session.isConnected) {
                Log.d(CAST_TAG, "Attaching to existing Cast session")
                switchToCastPlayer()
                true
            } else {
                Log.d(CAST_TAG, "No connected Cast session to attach to")
                false
            }
        } catch (e: Exception) {
            Log.w(CAST_TAG, "attachToCurrentCastSession failed", e)
            false
        }
    }

    // ── Sonos switching ──────────────────────────────────────────────────
    /**
     * Hand the active book off to a Sonos speaker. The local Player UI then acts
     * as a remote: all transport commands route through [SonosMixingAudioPlayer]
     * and the UI reflects the speaker's polled state. Mirrors [switchToCastPlayer].
     */
    fun switchToSonosPlayer(device: SonosDevice) {
        recoveryStore.clear()
        val book = activeBook ?: return
        // Audio plays on the Sonos speaker, so phone audio-focus changes (calls,
        // notifications, other apps) must not pause/duck it. Release any focus the
        // local player held and ignore focus for the rest of the Sonos session.
        focusManager.disableAudioFocus = true
        focusManager.abandonFocus()
        // One remote at a time: end any active Cast session.
        try {
            val castContext = CastContext.getSharedInstance(mContext)
            if (castContext.sessionManager.currentCastSession != null) {
                castContext.sessionManager.endCurrentSession(true)
            }
        } catch (_: Exception) {}

        // Ensure the embedded LAN media server is running so Sonos has a URL to fetch.
        com.krossreg.frostbooksplayer.PlayerInstance.startService()

        val currentFile = mPlayer.currentPlay
        val currentPos = mPlayer.currentPlayTime
        val shouldContinuePlaying = playbackRequested

        val sonos = SonosMixingAudioPlayer(mContext, device).also {
            it.mEventListener = mixingAudioPlayerEventListener
            // Same rule as Cast: a lost speaker connection is a failure, not a
            // user action, so pause instead of auto-resuming local playback.
            it.onConnectionLost = { switchBackFromSonos(resumeLocally = false) }
        }
        mSonosMixingAudioPlayer = sonos

        val index = currentFile?.let { f -> book.audioFileList.indexOfFirst { it.id == f.id } } ?: 0
        sonos.setMediaItems(book.audioFileList, if (index != -1) index else 0, (currentPos * 1000).toLong())
        // As with Cast, expose the remote player before ExoPlayer's pause callback
        // reaches the service's foreground-state observer.
        mPlayer = sonos
        mExoAudioPlayer.pause()
        if (shouldContinuePlaying) mPlayer.play()
        externalOutputChangedListener?.invoke(true)
    }

    /** Stop casting to Sonos and resume locally at the same file/position.
     *  [resumeLocally] is false for failure paths (lost speaker connection) so
     *  playback pauses instead of starting on the phone by itself. */
    fun switchBackFromSonos(resumeLocally: Boolean = true) {
        val sonos = mSonosMixingAudioPlayer ?: run { mPlayer = mExoAudioPlayer; return }
        val currentFile = sonos.currentPlay
        val currentPos = sonos.currentPlayTime
        val shouldResume = playbackRequested && resumeLocally

        sonos.pause()
        sonos.destroy()
        mSonosMixingAudioPlayer = null

        // Back on local audio — restore normal audio-focus handling.
        focusManager.disableAudioFocus = false
        mPlayer = mExoAudioPlayer
        activeBook?.let { book ->
            if (currentFile != null) {
                val index = book.audioFileList.indexOfFirst { it.id == currentFile.id }
                mExoAudioPlayer.seekToFile(if (index != -1) index else 0)
                mExoAudioPlayer.seekTo(currentPos)
            }
        }
        if (shouldResume) {
            // Same guard as switchBackFromCast: never let local playback start
            // when Android refuses to run the media service from the background.
            if (com.krossreg.frostbooksplayer.PlayerInstance.startForegroundPlaybackService()) {
                play()
            } else {
                playbackRequested = false
                state = State.PAUSED
            }
        } else {
            playbackRequested = false
            state = State.PAUSED
        }
        externalOutputChangedListener?.invoke(false)
    }

    fun isCastingToSonos(): Boolean = mSonosMixingAudioPlayer != null

    fun isCastingToGoogleCast(): Boolean = mPlayer === mCastMixingAudioPlayer

    /** End the active remote session and restore the phone player at its last
     * remote position. Used by the unified device picker for both Sonos and Cast. */
    fun disconnectRemotePlayback() {
        if (mSonosMixingAudioPlayer != null) {
            switchBackFromSonos()
            return
        }

        if (mPlayer === mCastMixingAudioPlayer) switchBackFromCast()
        try {
            CastContext.getSharedInstance(mContext).sessionManager.endCurrentSession(true)
        } catch (e: Exception) {
            Log.w(CAST_TAG, "Could not end Cast session", e)
        }
    }

    fun setPlayer(player: MixingAudioPlayer) { mPlayer = player }
    fun switchToDefaultPlayer() {
        // Back on local audio — restore normal audio-focus handling.
        focusManager.disableAudioFocus = false
        // Stop the Cast player from reporting into AudioBookPlayer when it is no
        // longer the active player (see switchBackFromCast).
        mCastMixingAudioPlayer?.mEventListener = null
        mPlayer = mExoAudioPlayer
    }

    // ── Playback control ─────────────────────────────────────────────────
    fun seek(totalSeconds: Float) {
        val book = activeBook ?: return
        val result = ChapterMath.seekToChapter(book.audioFileList, totalSeconds) ?: return
        playTrack(result.first, result.second)
    }

    /**
     * Applies an externally synchronized book position without changing the requested transport
     * state. Unlike [seek], this will not start a paused player.
     */
    fun applyExternalProgress(totalSeconds: Float): Boolean {
        val book = activeBook ?: return false
        val target = ChapterMath.seekToChapter(book.audioFileList, totalSeconds) ?: return false
        var chapterStart = 0f
        book.audioFileList.forEachIndexed { index, file ->
            file.elapsedSeconds = (totalSeconds - chapterStart).coerceIn(0f, file.durationinSecs)
            if (index == target.first) book.currentIndex = index
            chapterStart += file.durationinSecs
        }
        mPlayer.seekToFile(target.first)
        mPlayer.seekTo(target.second)
        return true
    }

    fun play(files: List<AudioFile>) { mPlayer.addAudioAssets(files); play() }
    fun play(book: AudioBook) {
        if (setBook(book)) play()
    }

    fun play(book: AudioBook, manifest: PlaybackManifest): Boolean {
        if (!setRemoteBook(book, manifest)) return false
        play()
        return true
    }

    fun restoreRemoteBook(book: AudioBook, manifest: PlaybackManifest): Boolean {
        if (!setRemoteBook(book, manifest, markActivity = false)) return false
        mPlayer.pause()
        playbackRequested = false
        pausedAtElapsedRealtime = null
        state = State.PAUSED
        return true
    }

    fun play() {
        val book = activeBook ?: return
        if (mState == State.PLAYING && pausedAtElapsedRealtime == null) {
            playbackRequested = true
            mPlayer.play()
            return
        }
        if (focusManager.disableAudioFocus || focusManager.requestFocus()) {
            playbackRequested = true
            pausedAtElapsedRealtime?.let { pausedAt ->
                if (autoRewindEnabled) {
                    val pausedFor = SystemClock.elapsedRealtime() - pausedAt
                    seekCurrentBookBy(-AutoRewind.secondsForPause(pausedFor))
                }
            }
            pausedAtElapsedRealtime = null
            // Bump last-activity the moment playback actually starts so this book
            // immediately becomes the "currently listening" item on Home — otherwise
            // a recently-read ebook can keep winning the lastActivity comparison.
            // Timestamp captured at call-site so DB ordering matches user-action ordering.
            val now = System.currentTimeMillis()
            audiobookDao?.let { dao ->
                ioScope.launch { dao.updateLastActivity(book.audioBookId, now) }
            }
            mPlayer.play()
        }
    }

    fun pause() {
        recoveryStore.clear()
        val wasPlaying = playbackRequested || mPlayer.state == State.PLAYING
        playbackRequested = false
        if (wasPlaying && pausedAtElapsedRealtime == null) {
            pausedAtElapsedRealtime = SystemClock.elapsedRealtime()
        }
        focusManager.abandonFocus()
        val f = mPlayer.currentPlay
        val t = mPlayer.currentPlayTime
        if (f != null) {
            progressStore.persistProgress(f, t, force = true)
            val book = activeBook
            if (wasPlaying && book != null && !book.isFinished) {
                val totalDuration = ChapterMath.calculateEffectiveTotalDuration(
                    book.audioFileList, f, mPlayer.currentPlayDuration
                )
                if (totalDuration.isFinite() && totalDuration > 0f) {
                    val totalElapsed = ChapterMath.calculateTotalElapsed(book.audioFileList, f, t)
                    readingActivitySyncCoordinator?.recordProgress(book, totalElapsed / totalDuration)
                }
            }
        }
        mPlayer.pause()
    }

    fun stop() {
        recoveryStore.clear()
        stopAudiobookActivity()
        playbackRequested = false
        pausedAtElapsedRealtime = null
        val f = mPlayer.currentPlay
        val t = mPlayer.currentPlayTime
        if (f != null) progressStore.persistProgress(f, t, force = true)
        mPlayer.pause()
        state = State.READY_TO_PLAY
    }

    /**
     * If [audioBookId] is the book currently loaded, stop playback and detach it. Used when a book
     * is being deleted from the device: it halts the player and empties the queue so it can't keep
     * streaming — or have [ProgressStore] re-persist progress to — files that are about to vanish.
     * No-op when a different book (or nothing) is loaded.
     */
    fun ejectIfCurrent(audioBookId: Long) {
        if (activeBook?.audioBookId != audioBookId) return
        stopAudiobookActivity()
        focusManager.abandonFocus()
        playbackRequested = false
        pausedAtElapsedRealtime = null
        mPlayer.pause()
        mPlayer.flushAndIncludeCurrent(true)
        activeBook = null
        state = State.READY_TO_PLAY
    }

    fun destroyInstance() {
        stopAudiobookActivity()
        playbackRequested = false
        pausedAtElapsedRealtime = null
        val f = mPlayer.currentPlay
        val t = mPlayer.currentPlayTime
        if (f != null) progressStore.persistProgress(f, t, force = true)
        mPlayer.destroy()
        playerThread.quitSafely()
    }

    fun setBook(book: AudioBook): Boolean {
        recoveryStore.clear()
        if (book.audioFileList.isEmpty()) {
            Log.e(
                "AudioBookPlayer",
                "Refusing to load audiobook ${book.audioBookId} (${book.name}): no chapters",
            )
            return false
        }
        if (book.audioFileList.any { it.path.startsWith("abs://") }) {
            Log.e(
                "AudioBookPlayer",
                "Refusing to load Audiobookshelf logical chapters without a playback manifest: ${book.audioBookId}",
            )
            return false
        }
        if (activeBook?.audioBookId == book.audioBookId) {
            refreshActiveBookIfChanged(book)
            return true
        }
        stopAudiobookActivity()
        pausedAtElapsedRealtime = null
        activeBook = book
        // Starting a finished book again means a fresh listen: clear the finished
        // flag and rewind progress to the start (in memory + DB) so it shows up in
        // "currently listening" and doesn't resume parked at the very end.
        if (book.isFinished) progressStore.resetBookProgress(book)
        // Bump lastActivity — user actively selected this book, so it should
        // become the "currently listening" item. Timestamp captured at call-site.
        val now = System.currentTimeMillis()
        audiobookDao?.let { dao ->
            ioScope.launch { dao.updateLastActivity(book.audioBookId, now) }
        }
        var index = book.currentIndex.coerceIn(0, book.audioFileList.size - 1)
        var position = book.audioFileList.getOrNull(index)?.elapsedSeconds ?: 0f
        val dur = book.audioFileList.getOrNull(index)?.durationinSecs ?: 0f
        if (position >= dur - 2f && dur > 0 && index < book.audioFileList.size - 1) {
            index++; position = 0f
        }
        // For local playback, replace the queue in one player-looper task. The
        // former flush/add/seek sequence used three separate tasks, leaving a
        // window in which an old queue transition could select its same-numbered
        // chapter after the new book had already become active.
        val cast = mCastMixingAudioPlayer
        val sonos = mSonosMixingAudioPlayer
        when {
            mPlayer === mExoAudioPlayer -> {
                mExoAudioPlayer.replaceAudioAssets(book.audioFileList, index, position)
            }
            mPlayer === cast -> {
                cast.setMediaItems(book.audioFileList, index, (position * 1000).toLong())
            }
            mPlayer === sonos -> {
                sonos.setMediaItems(book.audioFileList, index, (position * 1000).toLong())
            }
            else -> {
                mPlayer.flushAndIncludeCurrent(true)
                mPlayer.addAudioAssets(book.audioFileList)
                mPlayer.seekToFile(index)
                if (position >= 0) mPlayer.seekTo(position)
            }
        }
        return true
    }

    private fun setRemoteBook(
        book: AudioBook,
        manifest: PlaybackManifest,
        markActivity: Boolean = true,
    ): Boolean {
        if (book.audioFileList.isEmpty()) return false
        stopAudiobookActivity()
        pausedAtElapsedRealtime = null
        if (book.isFinished) progressStore.resetBookProgress(book)
        if (markActivity) {
            val now = System.currentTimeMillis()
            audiobookDao?.let { dao -> ioScope.launch { dao.updateLastActivity(book.audioBookId, now) } }
        }
        val chapterIndex = book.currentIndex.coerceIn(0, book.audioFileList.lastIndex)
        val chapterPosition = book.audioFileList[chapterIndex].elapsedSeconds.coerceAtLeast(0f)

        val cast = mCastMixingAudioPlayer
        val sonos = mSonosMixingAudioPlayer
        if (mPlayer === mExoAudioPlayer) {
            activeBook = book
            mExoAudioPlayer.replacePlaybackManifest(manifest, book.audioFileList, chapterIndex, chapterPosition)
            return true
        }

        // Speakers fetch these URLs themselves and therefore cannot receive private
        // bearer/custom headers. Only token-free direct-play session assets are valid.
        if (manifest.assets.any { it.requestHeaders.isNotEmpty() }) return false
        val globalStart = (manifest.chapters.getOrNull(chapterIndex)?.startSeconds ?: 0.0) + chapterPosition
        val physicalFiles = manifest.assets.mapIndexed { index, asset ->
            AudioFile(
                id = index.toLong(),
                index = index,
                path = asset.uri,
                name = "Track ${index + 1}",
                durationinSecs = asset.durationSeconds.toFloat(),
                elapsedSeconds = (globalStart - asset.startSeconds).coerceIn(0.0, asset.durationSeconds).toFloat(),
                audioBookId = book.audioBookId,
                artist = book.author,
                album = book.name,
                cover = book.albumArt,
                size = 0L,
            )
        }
        val externalBook = book.copy(
            audioFileList = LinkedList(physicalFiles),
            currentIndex = manifest.assets.indexOf(manifest.assetFor(globalStart)).coerceAtLeast(0),
        )
        activeBook = externalBook
        val index = externalBook.currentIndex
        val position = externalBook.audioFileList[index].elapsedSeconds
        when {
            mPlayer === cast -> cast.setMediaItems(externalBook.audioFileList, index, (position * 1000).toLong())
            mPlayer === sonos -> sonos.setMediaItems(externalBook.audioFileList, index, (position * 1000).toLong())
            else -> return false
        }
        return true
    }

    /**
     * Rebuilds the player queue when a scan changes the logical chapter layout of the active
     * physical file. The old book-global playback position is mapped onto the new layout, so
     * enabling or disabling automatic chapters does not restart the book.
     */
    fun refreshActiveBookIfChanged(book: AudioBook): Boolean {
        val previousBook = activeBook ?: return false
        if (previousBook.audioBookId != book.audioBookId) return false
        if (ChapterMath.hasSameChapterLayout(previousBook.audioFileList, book.audioFileList)) {
            return false
        }
        if (book.audioFileList.isEmpty()) return false

        val shouldContinuePlaying = playbackRequested
        val globalPosition = currentPlaybackTime.coerceAtLeast(0F)
        val target = ChapterMath.seekToChapter(book.audioFileList, globalPosition)
            ?: (0 to 0F)

        mPlayer.pause()
        mPlayer.flushAndIncludeCurrent(true)
        activeBook = book
        book.currentIndex = target.first
        book.audioFileList[target.first].elapsedSeconds = target.second
        mPlayer.addAudioAssets(book.audioFileList)
        mPlayer.seekToFile(target.first)
        mPlayer.seekTo(target.second)
        if (shouldContinuePlaying) {
            mPlayer.play()
        } else {
            state = State.PAUSED
        }
        return true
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
        if (index < 0) return
        val elapsed = mPlayer.currentPlayTime.coerceAtLeast(0f)
        val targetIndex = ChapterNavigation.previousIndex(index, elapsed)
        if (targetIndex == index) {
            mPlayer.seekTo(0f)
        } else {
            playTrack(targetIndex)
        }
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
        playbackRequested = false
        pausedAtElapsedRealtime = null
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
    fun isPlaying() = playbackRequested && mState == State.PLAYING
    fun isPaused() = !playbackRequested && state == State.PAUSED
    fun getPlaybackSpeed() = mPlayer.playbackRate
    fun setPlaybackSpeed(speed: Float) {
        mPlayer.playbackRate = speed
        if (isPlaying()) {
            activeBook?.let { book ->
                activityTracker.start(
                    ActivityTracker.CHANNEL_AUDIOBOOK,
                    ActivityTypes.AUDIOBOOK,
                    book.audioBookId,
                    speed
                )
            }
        }
    }
    fun isAutoRewindEnabled(): Boolean = autoRewindEnabled

    fun setAutoRewindEnabled(enabled: Boolean) {
        autoRewindEnabled = enabled
        mContext.getSharedPreferences(mContext.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_AUTO_REWIND, enabled)
            .apply()
    }

    fun isSkipSilenceEnabled(): Boolean = skipSilenceEnabled

    /**
     * Persists the user's preference and updates the local ExoPlayer immediately.
     * Cast and Sonos own their remote audio pipelines, so the preference takes effect
     * the next time local audiobook playback is active.
     */
    fun setSkipSilenceEnabled(enabled: Boolean) {
        skipSilenceEnabled = enabled
        mContext.getSharedPreferences(mContext.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_SKIP_SILENCE, enabled)
            .apply()
        mExoAudioPlayer.setSkipSilenceEnabled(enabled)
    }

    fun getSkipSilenceMinimumDurationSeconds(): Int = skipSilenceMinimumDurationSeconds

    fun setSkipSilenceMinimumDurationSeconds(seconds: Int) {
        val clampedSeconds = seconds.coerceIn(
            MIN_SKIP_SILENCE_MINIMUM_SECONDS,
            MAX_SKIP_SILENCE_MINIMUM_SECONDS,
        )
        if (skipSilenceMinimumDurationSeconds == clampedSeconds) return

        skipSilenceMinimumDurationSeconds = clampedSeconds
        mContext.getSharedPreferences(mContext.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit()
            .putInt(PREF_SKIP_SILENCE_MINIMUM_SECONDS, clampedSeconds)
            .apply()
        mExoAudioPlayer.setMinimumSilenceDurationSeconds(clampedSeconds)
    }
    fun setVolume(volume: Float) {
        mVolume = volume
        applyVolume()
    }

    /** Effective volume = user volume × audio-focus ducking × sleep-timer fade. */
    private fun applyVolume() {
        mPlayer.volume = mVolume * focusManager.transients() * mSleepFadeFactor
    }

    fun calculateTotalDuration(book: AudioBook): Float =
        ChapterMath.calculateTotalDuration(book.audioFileList)

    fun calculateTotalElapsed(book: AudioBook, currentFile: AudioFile, chapterElapsed: Float): Float =
        ChapterMath.calculateTotalElapsed(book.audioFileList, currentFile, chapterElapsed)

    // ── Sleep timer (delegate) ───────────────────────────────────────────
    fun setSleepTimer(minutes: Int) {
        recoveryStore.clear()
        resetSleepFade()
        sleepTimer.setTimer(minutes, sleepTimerFadeEnabled())
    }

    fun setSleepTimerEndOfChapter(fadeOut: Boolean = false) {
        recoveryStore.clear()
        resetSleepFade()
        sleepTimer.setEndOfChapter(fadeOut)
    }

    fun cancelSleepTimer() {
        sleepTimer.cancel()
        resetSleepFade()
    }

    /** Remaining millis on a fixed-duration sleep timer, or null when none is armed. */
    val sleepTimerRemainingMillis: Long? get() = sleepTimer.remainingMillis
    val isSleepTimerActive: Boolean get() = sleepTimer.isActive
    val isSleepTimerEndOfChapter: Boolean get() = sleepTimer.isEndOfChapter
    val isSleepTimerEndOfChapterFadeOut: Boolean get() = sleepTimer.isEndOfChapterFadeOut

    private fun resetSleepFade() {
        mSleepFadeFactor = 1f
        applyVolume()
    }

    private fun sleepTimerFadeEnabled(): Boolean =
        mContext.getSharedPreferences(
            mContext.getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE,
        )
            .getBoolean("sleep_timer_fade", true)

    private fun stopAudiobookActivity() {
        if (!audiobookActivityActive) return
        audiobookActivityActive = false
        activityTracker.stop(ActivityTracker.CHANNEL_AUDIOBOOK)
        activeBook?.let {
            readingActivitySyncCoordinator?.recordActivityStopped(
                it,
                ActivityTracker.CHANNEL_AUDIOBOOK,
            )
        }
    }

}
