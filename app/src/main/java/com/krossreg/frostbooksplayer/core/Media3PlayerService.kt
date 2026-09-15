package com.krossreg.frostbooksplayer.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.krossreg.frostbooksplayer.core.cast.MediaCastServer
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.PlayListener
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.objects.StateListener
import com.krossreg.frostbooksplayer.utils.ImageUtils
import com.krossreg.frostbooksplayer.widget.WidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfPlaybackCoordinator

@OptIn(UnstableApi::class)
class Media3PlayerService : MediaLibraryService(), PlayListener, StateListener {

    private var mediaSession: MediaLibrarySession? = null
    private var ttsMediaSession: MediaLibrarySession? = null
    private var mediaCastServer: MediaCastServer? = null
    private lateinit var androidAutoCatalog: AndroidAutoCatalog
    private var lastActiveSession: MediaLibrarySession? = null

    // Cached player state — avoids calling ExoPlayer getters from main thread
    // (e.g. in onTaskRemoved). Updated from listener callbacks on the correct threads.
    private var isAudiobookPlaying: Boolean = false
    private var isTtsPlaying: Boolean = false
    // Media3 derives foreground state from the local ExoPlayer session. During
    // Cast/Sonos playback that session is paused, but this service still hosts
    // the LAN stream the receiver is actively consuming, so we must explicitly
    // remain foreground for the lifetime of the remote session.
    private var remoteForegroundActive: Boolean = false

    // Guards replaceMediaItem — only fires when chapter or artwork actually changes.
    private var lastMediaId = ""
    private var lastArtworkHash = -1
    @Volatile private var cachedArtworkBitmap: Bitmap? = null
    @Volatile private var cachedArtworkBytes: ByteArray? = null
    private var artworkCompressionGeneration = 0
    private var artworkCompressionJob: Job? = null

    // ── Home-screen widget refresh ───────────────────────────────────────────
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var widgetUpdateJob: Job? = null

    /** Mirrors TTS playback state into the widget (the audiobook side is covered
     *  by the StateListener / PlayListener this service already implements). */
    private val ttsWidgetListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            isTtsPlaying = isPlaying
            if (isPlaying) lastActiveSession = ttsMediaSession
            refreshWidget()
        }
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = refreshWidget()
    }

    companion object {
        private const val TAG = "Media3PlayerService"

        // Must match the channel registered in createNotificationChannel().
        private const val CHANNEL_ID = "media_playback_channel"

        // Must match the ID given to DefaultMediaNotificationProvider so that
        // our initial startForeground() and Media3's later updates share one slot.
        private const val NOTIFICATION_ID = 1001

        // Custom session commands for audiobook chapter navigation.
        val CMD_PREV_CHAPTER = SessionCommand("ACTION_PREV_CHAPTER", Bundle.EMPTY)
        val CMD_NEXT_CHAPTER = SessionCommand("ACTION_NEXT_CHAPTER", Bundle.EMPTY)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // MediaSession callback
    // ─────────────────────────────────────────────────────────────────────────

    private inner class SessionCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            // Keep Media3's session + library command set and add our chapter controls.
            val sessionCommands = androidAutoSessionCommands()

            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_PREV_CHAPTER.customAction -> {
                    try {
                        // AudioBookPlayer.previous() rewinds to the chapter start when
                        // elapsed > a threshold, or jumps to the prior chapter — correct
                        // audiobook UX, and it's already implemented in AudioBookPlayer.
                        PlayerInstance.getInstance().previous()
                    } catch (e: Exception) {
                        Log.e(TAG, "CMD_PREV_CHAPTER error", e)
                    }
                }
                CMD_NEXT_CHAPTER.customAction -> {
                    try {
                        PlayerInstance.getInstance().skip()
                    } catch (e: Exception) {
                        Log.e(TAG, "CMD_NEXT_CHAPTER error", e)
                    }
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            androidAutoCatalog.grantArtworkAccess(browser.packageName)
            return Futures.immediateFuture(
                LibraryResult.ofItem(androidAutoCatalog.rootItem(), androidAutoCatalog.rootParams(params))
            )
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = serviceScope.future(Dispatchers.IO) {
            try {
                androidAutoCatalog.grantArtworkAccess(browser.packageName)
                // Android Auto and AAOS don't support paging through a browse level. Return
                // the complete driver-safe level and let the host apply its distraction limit.
                LibraryResult.ofItemList(androidAutoCatalog.children(parentId), params)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to load Android Auto children for $parentId", e)
                LibraryResult.ofError(SessionError.ERROR_IO, params)
            }
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> = serviceScope.future(Dispatchers.IO) {
            try {
                androidAutoCatalog.grantArtworkAccess(browser.packageName)
                androidAutoCatalog.item(mediaId)?.let { LibraryResult.ofItem(it, null) }
                    ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to load Android Auto item $mediaId", e)
                LibraryResult.ofError(SessionError.ERROR_IO)
            }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> = serviceScope.future(Dispatchers.IO) {
            try {
                val count = androidAutoCatalog.search(query).size
                session.notifySearchResultChanged(browser, query, count, params)
                LibraryResult.ofVoid(params)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to search Android Auto library", e)
                LibraryResult.ofError(SessionError.ERROR_IO, params)
            }
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = serviceScope.future(Dispatchers.IO) {
            try {
                androidAutoCatalog.grantArtworkAccess(browser.packageName)
                LibraryResult.ofItemList(
                    AndroidAutoCatalog.page(androidAutoCatalog.search(query), page, pageSize),
                    params
                )
            } catch (e: Exception) {
                Log.e(TAG, "Unable to return Android Auto search results", e)
                LibraryResult.ofError(SessionError.ERROR_IO, params)
            }
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val requestedItem = mediaItems.getOrNull(startIndex.takeIf { it in mediaItems.indices } ?: 0)
                ?: return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs)
                )
            val query = requestedItem.requestMetadata.searchQuery?.toString()

            if (!AndroidAutoCatalog.isBookId(requestedItem.mediaId) && query.isNullOrBlank()) {
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs)
                )
            }

            return serviceScope.future(Dispatchers.IO) {
                val selection = androidAutoCatalog.playableSelection(requestedItem.mediaId, query)
                    ?: throw IllegalArgumentException("Unknown audiobook request: ${requestedItem.mediaId}")

                // setBook() queues the complete logical chapter list on ExoPlayer's looper and
                // restores the saved chapter/position. Media3 then calls play() on our forwarding
                // player, which routes through AudioBookPlayer and its progress/audio-focus path.
                if (selection.book.remoteItemId != null && selection.book.audioFileList.any { it.path.startsWith("abs://") }) {
                    val remote = EntryPointAccessors.fromApplication(
                        applicationContext,
                        AudiobookshelfServiceEntryPoint::class.java,
                    ).playback()
                    check(remote.play(selection.book)) { "Audiobookshelf playback is unavailable" }
                } else {
                    check(PlayerInstance.getInstance().setBook(selection.book)) {
                        "Audiobook has no playable chapters"
                    }
                }
                MediaSession.MediaItemsWithStartPosition(
                    listOf(selection.mediaItem),
                    C.INDEX_UNSET,
                    C.TIME_UNSET
                )
            }
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = serviceScope.future(Dispatchers.IO) {
            val selection = androidAutoCatalog.resumeSelection()
                ?: throw UnsupportedOperationException("No audiobook is available to resume")
            if (isForPlayback) {
                if (selection.book.remoteItemId != null && selection.book.audioFileList.any { it.path.startsWith("abs://") }) {
                    val remote = EntryPointAccessors.fromApplication(
                        applicationContext,
                        AudiobookshelfServiceEntryPoint::class.java,
                    ).playback()
                    check(remote.play(selection.book)) { "Audiobookshelf playback is unavailable" }
                } else {
                    check(PlayerInstance.getInstance().setBook(selection.book)) {
                        "Audiobook has no playable chapters"
                    }
                }
            }
            MediaSession.MediaItemsWithStartPosition(
                listOf(selection.mediaItem),
                C.INDEX_UNSET,
                C.TIME_UNSET
            )
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Lifecycle
    // ─────────────────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")

        createNotificationChannel()

        val database = com.krossreg.frostbooksplayer.core.db.AudioDatabase.getDatabase(this)
        androidAutoCatalog = AndroidAutoCatalog(this, database.getAudioBookDao())

        // Point Media3's built-in notification provider at our channel and ID.
        // Without this, DefaultMediaNotificationProvider uses channel ID
        // "media_session_service" — a different channel than the one we created —
        // so the notification ends up in the wrong bucket on Android O+.
        setMediaNotificationProvider(AudiobookNotificationProvider())


        // Resolve dependencies. If anything is missing we must still satisfy
        // Android's FGS contract (call startForeground) before stopping.
        val audioBookPlayer = try {
            PlayerInstance.getInstance()
        } catch (e: Exception) {
            Log.w(TAG, "PlayerInstance not initialized, attempting auto-initialization")
            try {
                PlayerInstance.initialize(
                    applicationContext,
                    database.getBookmarkDao(),
                    database.getAudioFileDao(),
                    database.getAudioBookDao()
                )
                PlayerInstance.getInstance()
            } catch (initException: Exception) {
                Log.e(TAG, "Failed to initialize PlayerInstance", initException)
                abortWithForeground(); return
            }
        }

        val exoPlayer = audioBookPlayer.getLocalPlayer().exoPlayer

        // Playback can start before this service is created. Seed the cache before
        // registering listeners so onGetSession() never needs to query ExoPlayer
        // from the service's main thread.
        isAudiobookPlaying = audioBookPlayer.isPlaying()

        // ── Notification button layout ────────────────────────────────────
        //
        //   [ ⏮ Prev chapter ]  [ ⏪ 30 s ]  ▶/⏸  [ ⏩ 30 s ]  [ ⏭ Next chapter ]
        //
        // Seek-back / seek-forward reuse built-in player commands. ExoPlayer is
        // already configured with 30 s increments (setSeekBackIncrementMs /
        // setSeekForwardIncrementMs in ExoAudioPlayer), so no extra wiring needed.
        // Play/pause is inserted automatically by Media3.


        val seekBackButton = CommandButton.Builder(CommandButton.ICON_SKIP_BACK_30)
            .setDisplayName("Rewind 30 s")
            .setPlayerCommand(Player.COMMAND_SEEK_BACK)
            .build()

        val seekForwardButton = CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_30)
            .setDisplayName("Forward 30 s")
            .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
            .build()


        val pendingIntent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        // Route the session's transport controls (notification / lock-screen / BT)
        // through AudioBookPlayer instead of letting them hit the raw ExoPlayer.
        // AudioBookPlayer.pause()/play() force-persist progress + last-activity and
        // manage audio focus; bypassing them (the previous behaviour) meant a pause
        // from the notification never saved progress — losing position on app death.
        val sessionPlayer = AudioBookSessionPlayer(exoPlayer, audioBookPlayer)

        mediaSession = MediaLibrarySession.Builder(this, sessionPlayer, SessionCallback())
            .setMediaButtonPreferences(
                ImmutableList.of( seekBackButton, seekForwardButton  )
            )
            .apply { pendingIntent?.let { setSessionActivity(it) } }
            .build()

        // ── KEY FIX: call addSession() ────────────────────────────────────
        // This is what actually triggers Media3's notification machinery.
        // Without it, onUpdateNotification() is never called during onCreate(),
        // startForeground() is never called, and Android throws a
        // RemoteServiceException after 5 seconds (the FGS timeout).
        addSession(mediaSession!!)
        lastActiveSession = mediaSession

        audioBookPlayer.addPlayListener(this)
        audioBookPlayer.addStateListener(this)

        // Push initial metadata so the notification shows book title + artwork
        // immediately rather than appearing blank.
        updateMetadataIfChanged(audioBookPlayer)

        setupTtsSession()
        
        mediaCastServer = MediaCastServer(this)
        PlayerInstance.mediaCastServer = mediaCastServer
        mediaCastServer?.start()

        refreshWidget()
    }

    private fun setupTtsSession() {
        val ttsPlayer = try {
            PlayerInstance.getTtsPlayer()
        } catch (e: Exception) {
            try {
                val db = com.krossreg.frostbooksplayer.core.db.AudioDatabase.getDatabase(this)
                PlayerInstance.initialize(
                    applicationContext,
                    db.getBookmarkDao(),
                    db.getAudioFileDao(),
                    db.getAudioBookDao()
                )
                PlayerInstance.getTtsPlayer()
            } catch (e: Exception) {
                return
            }
        }

        val pendingIntent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(
                this, 1, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        ttsMediaSession = MediaLibrarySession.Builder(
            this,
            ttsPlayer,
            object : MediaLibrarySession.Callback {},
        )
            .setId("TtsSession")
            .apply { pendingIntent?.let { setSessionActivity(it) } }
            .build()

        addSession(ttsMediaSession!!)

        // TtsPlayer uses the main looper, so this initial read is thread-safe.
        // As with audiobook playback, narration may predate service creation.
        isTtsPlaying = ttsPlayer.isPlaying
        if (isTtsPlaying) lastActiveSession = ttsMediaSession

        // TtsPlayer's application looper is the main looper, so attaching here
        // (onCreate / onStartCommand both run on main) is safe.
        ttsMediaSession?.player?.addListener(ttsWidgetListener)
    }

    /**
     * Let Media3 handle local/TTS notification foreground state. Remote playback is
     * different: the session player is the deliberately-paused local ExoPlayer, so
     * Media3 would asynchronously demote this service even though it is still the
     * HTTP origin used by Cast/Sonos. Once background-restricted, a later session
     * update can no longer promote it and Android throws
     * ForegroundServiceStartNotAllowedException.
     *
     * Do not enter Media3's asynchronous notification pipeline while remote playback
     * is active. Keep our remote-stream notification in the foreground instead.
     */
    override fun onUpdateNotification(session: MediaSession, startInForeground: Boolean) {
        val audioBookPlayer = runCatching { PlayerInstance.getInstance() }.getOrNull()
        if (audioBookPlayer != null && isRemotePlaybackActive(audioBookPlayer)) {
            remoteForegroundActive = true
            startRemoteStreamingForeground(audioBookPlayer)
            return
        }

        if (remoteForegroundActive) remoteForegroundActive = false
        super.onUpdateNotification(session, startInForeground)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val abp = try {
            PlayerInstance.getInstance()
        } catch (e: Exception) {
            try {
                val db = com.krossreg.frostbooksplayer.core.db.AudioDatabase.getDatabase(this)
                PlayerInstance.initialize(
                    applicationContext,
                    db.getBookmarkDao(),
                    db.getAudioFileDao(),
                    db.getAudioBookDao()
                )
                PlayerInstance.getInstance()
            } catch (e: Exception) {
                null
            }
        }
        
        if (abp != null && isRemotePlaybackActive(abp)) {
            remoteForegroundActive = true
            // Satisfy startForegroundService() before artwork/metadata work. The
            // attached crash was Android's five-second FGS deadline expiring here.
            startRemoteStreamingForeground(abp)
        }

        abp?.let { updateMetadataIfChanged(it) }
        
        // Ensure TTS session is also initialized if it was missed in onCreate
        if (ttsMediaSession == null) {
            setupTtsSession()
        }

        val result = super.onStartCommand(intent, flags, startId)
        if (intent == null && abp != null && abp.getCurrentBook() == null) {
            recoverInterruptedPlayback(abp)
        }
        return result
    }

    private var recoveryAttempted = false

    private fun recoverInterruptedPlayback(player: AudioBookPlayer) {
        if (recoveryAttempted) return
        recoveryAttempted = true
        val store = PlaybackRecoveryStore(this)
        val checkpoint = store.read() ?: return
        serviceScope.launch {
            try {
                val selection = withContext(Dispatchers.IO) {
                    androidAutoCatalog.playableSelection("frostbooks:book:${checkpoint.bookId}", null)
                } ?: return@launch
                withContext(Dispatchers.Main) {
                    // A transport action or book selection while Room was loading wins.
                    if (store.read() != checkpoint || player.getCurrentBook() != null ||
                        player.isExternalOutputActive() || PlayerInstance.peekTtsPlayer()?.isPlaying == true
                    ) return@withContext
                    store.clear() // Consume before playback: failures cannot create a restart loop.
                    val book = selection.book
                    if (book.isFinished || book.audioFileList.any { it.path.startsWith("abs://") }) return@withContext
                    val chapter = book.audioFileList.getOrNull(checkpoint.chapter) ?: return@withContext
                    player.restoreActiveBook(book)
                    player.resumeRestored(chapter, checkpoint.seconds)
                    player.play()
                    Log.i(TAG, "Recovered interrupted audiobook playback")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                store.clear()
                Log.e(TAG, "Unable to recover interrupted playback", error)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        val isFallbackMediaButton = controllerInfo.connectionHints.getString(
            CONNECTION_HINT_KEY_CONTROLLER_INFO_TYPE
        ) == Intent.ACTION_MEDIA_BUTTON
        return if (isFallbackMediaButton) {
            lastActiveSession ?: mediaSession
        } else {
            // Media browsers (including Android Auto and AAOS) always need the session that
            // exposes the audiobook tree. The TTS session remains independently discoverable
            // to the platform through its token and notification.
            mediaSession
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Cached flags avoid calling ExoPlayer getters from the main thread
        // (ExoPlayer.verifyApplicationThread() throws off its looper). The remote
        // check is additionally performed live: isCastingToGoogleCast()/isCastingToSonos()
        // are plain reference comparisons, and the cached remoteForegroundActive flag
        // can be stale (e.g. the service was started before a hand-off completed).
        // Stopping the service here would kill the LAN stream the Cast/Sonos receiver
        // is actively consuming — and would leave Media3 unable to promote a running
        // service later (background startForegroundService() then throws
        // ForegroundServiceStartNotAllowedException and crashes the process).
        val remoteActive = remoteForegroundActive ||
            runCatching { PlayerInstance.getInstance() }.getOrNull()?.let(::isRemotePlaybackActive) == true
        if (!isAudiobookPlaying && !isTtsPlaying && !remoteActive) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        // No catalog sync here: the playback coordinator already flushes progress on
        // pause/completion, and firing a full crawl from onDestroy meant every service
        // teardown paid for a library-wide reconciliation. Stale-triggered syncs from
        // MainActivity.onStart cover the rest.
        mediaCastServer?.stop()
        try {
            val abp = PlayerInstance.getInstance()
            abp.removePlayListener(this)
            abp.removeStateListener(this)
        } catch (_: Exception) {}
        try { ttsMediaSession?.player?.removeListener(ttsWidgetListener) } catch (_: Exception) {}
        serviceScope.cancel()
        mediaSession?.run { release(); mediaSession = null }
        ttsMediaSession?.run { release(); ttsMediaSession = null }
        super.onDestroy()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PlayListener / StateListener
    // ─────────────────────────────────────────────────────────────────────────

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        Log.d(TAG, "onBookStarted: ${book.name} – ${file.name}")
        lastMediaId = ""; lastArtworkHash = -1   // force a metadata refresh
        updateMetadataIfChanged(PlayerInstance.getInstance())
        refreshWidget()
    }

    override fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float,
        totalElapsedTime: Float,
        totalDuration: Float
    ) {
        // Media3 syncs the seek bar automatically via ExoPlayer state.
        // We only intervene if the chapter ID has changed without onBookStarted
        // firing (edge case — e.g. direct index seek by the UI layer).
        val expectedId = "book_${book.audioBookId}_chapter_${file.index}"
        if (lastMediaId != expectedId) updateMetadataIfChanged(PlayerInstance.getInstance())
    }

    override fun onStateChanged(state: State) {
        // Media3 reacts to ExoPlayer playback state changes automatically; we
        // additionally refresh the home-screen widget's play/pause state.
        isAudiobookPlaying = state == State.PLAYING
        if (isAudiobookPlaying) lastActiveSession = mediaSession
        val audioBookPlayer = runCatching { PlayerInstance.getInstance() }.getOrNull()
        val isRemote = audioBookPlayer?.let(::isRemotePlaybackActive) == true
        if (isRemote) {
            remoteForegroundActive = true
            audioBookPlayer?.let(::startRemoteStreamingForeground)
        } else if (remoteForegroundActive) {
            remoteForegroundActive = false
            // When local playback is active Media3 owns the foreground slot and
            // will replace our notification. If playback ended, remove ours.
            if (state != State.PLAYING) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            }
        }
        refreshWidget()
    }

    private fun isRemotePlaybackActive(audioBookPlayer: AudioBookPlayer): Boolean =
        audioBookPlayer.isCastingToGoogleCast() || audioBookPlayer.isCastingToSonos()

    /**
     * Foreground notification used while this process is the HTTP origin for a
     * remote receiver. The regular Media3 notification follows local ExoPlayer,
     * which is intentionally paused during a hand-off and therefore cannot meet
     * Android's foreground-service contract by itself.
     */
    private fun startRemoteStreamingForeground(audioBookPlayer: AudioBookPlayer): Boolean {
        val bookTitle = audioBookPlayer.activeBook?.name ?: getString(R.string.app_name)
        val destination = when {
            audioBookPlayer.isCastingToGoogleCast() -> "Google Cast"
            audioBookPlayer.isCastingToSonos() -> "Sonos"
            else -> "remote speaker"
        }
        val pendingIntent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(
                this,
                2,
                it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
        val sessionToken = mediaSession?.platformToken
        val notificationBuilder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(bookTitle)
            .setContentText("Streaming to $destination")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply { pendingIntent?.let(::setContentIntent) }

        sessionToken?.let { token ->
            // Notification.isMediaNotification() requires both MediaStyle and a
            // framework MediaSession token on current Android releases.
            notificationBuilder.setStyle(
                androidx.media.app.NotificationCompat.MediaStyle().setMediaSession(
                    android.support.v4.media.session.MediaSessionCompat.Token.fromToken(token)
                )
            )
        }
        val notification = notificationBuilder.build()

        // Android links a media-playback FGS to its MediaSession through this
        // framework extra. Media3 normally adds it immediately before posting its
        // own notification, but this remote-stream notification bypasses Media3.
        // Without the token Android 15/16 calls
        // setFgsIfNoSessionIsLinkedToNotification(), demotes the service after the
        // media-session grace period, and Samsung then freezes the process — which
        // stalls the phone-hosted HLS stream until the app returns to foreground.
        sessionToken?.let { token ->
            notification.extras.putParcelable(
                android.app.Notification.EXTRA_MEDIA_SESSION,
                token,
            )
        } ?: Log.e(TAG, "Remote foreground notification has no audiobook session token")

        return try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: IllegalStateException) {
            // Android 12+ can reject promotion if an OEM or the system has already
            // demoted this long-running service while the app is backgrounded. The
            // receiver failure must never take the whole app process down.
            Log.e(TAG, "Android refused remote-stream foreground promotion", e)
            false
        }
    }

    /**
     * Debounced widget refresh — coalesces the burst of state callbacks that
     * fire around a single play/pause into one [WidgetUpdater.pushPlayingState]
     * (re-syncs the widget's stored play state to the live player and re-renders).
     * A no-op when no widget is placed on the home screen.
     */
    private fun refreshWidget() {
        widgetUpdateJob?.cancel()
        widgetUpdateJob = serviceScope.launch {
            delay(250)
            try {
                WidgetUpdater.pushPlayingState(applicationContext)
            } catch (e: Exception) {
                Log.w(TAG, "Widget refresh failed", e)
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Metadata
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Rebuilds the current [MediaItem] with up-to-date metadata + artwork and
     * calls [Player.replaceMediaItem] so Media3 refreshes the notification.
     *
     * Gated by [lastMediaId] / [lastArtworkHash] to avoid the redundant
     * [Player.replaceMediaItem] call that would otherwise fire on every
     * 500 ms progress tick.
     */
    private fun updateMetadataIfChanged(audioBookPlayer: AudioBookPlayer) {
        val player = mediaSession?.player ?: return
        // Hop to the player's application looper *first*. ExoPlayer is built with its own
        // looper, so this is almost always called from another thread -- and the hop used to
        // happen at the end, after lastMediaId/lastArtworkHash had already been written. The
        // re-entrant call then matched the values it had just recorded, returned at the guard
        // below, and replaceMediaItem() never ran: the session kept whatever metadata ExoPlayer
        // derived from the stream's own tags, with no artwork at all.
        if (player.applicationLooper != Looper.myLooper()) {
            Handler(player.applicationLooper).post { updateMetadataIfChanged(audioBookPlayer) }
            return
        }

        val book = audioBookPlayer.activeBook ?: return
        val file = audioBookPlayer.currentPlay ?: return

        val mediaId = "book_${book.audioBookId}_chapter_${file.index}"
        val artworkBytes = resolveArtwork(audioBookPlayer)
        val artworkHash = artworkBytes?.contentHashCode() ?: -1

        if (mediaId == lastMediaId && artworkHash == lastArtworkHash) return
        lastMediaId = mediaId
        lastArtworkHash = artworkHash

        Log.d(TAG, "Updating metadata: $mediaId, artwork=${artworkBytes != null}")

        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(book.name)           // first line in notification
            .setArtist(file.name)          // second line — chapter name
            .setAlbumTitle(book.name)
            .setAlbumArtist(book.author)
            .setDisplayTitle(book.name)
            .setIsPlayable(true)
            .setDurationMs((file.durationinSecs * 1000).toLong())
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)

        artworkBytes?.let {
            if (ImageUtils.isValidImageData(it)) {
                metadataBuilder.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
        }
        
        // Served by AndroidAutoArtworkProvider, the same source the browse tree uses. This used
        // to be MediaCastServer's LAN URL, which made now-playing artwork depend on the phone
        // holding a Wi-Fi address and on that server's ephemeral port -- so in a car, where
        // there is usually no Wi-Fi, Android Auto had no artwork to fetch. The cast server's URL
        // is still the right one for Cast and Sonos receivers, which are genuinely off-device.
        metadataBuilder.setArtworkUri(
            androidAutoArtworkUri(
                applicationContext,
                book.audioBookId,
                versionKey = artworkHash.toString(),
            )
        )

        val index = player.currentMediaItemIndex
        if (index < 0 || player.mediaItemCount <= 0) return

        // Derive the replacement from the item already queued rather than rebuilding it from
        // file.path. ExoPlayer only swaps metadata when the LocalConfiguration is unchanged; a
        // freshly built URI differs (a streamed Audiobookshelf item carries auth headers that
        // this rebuild would drop), which would re-prepare the source and restart playback.
        val updatedItem = player.getMediaItemAt(index).buildUpon()
            .setMediaId(mediaId)
            .setMediaMetadata(metadataBuilder.build())
            .build()
        player.replaceMediaItem(index, updatedItem)
    }

    /**
     * Resolves artwork for [MediaMetadata]. Existing encoded book bytes are
     * reused directly; bitmap-only artwork is compressed once on an IO worker
     * and schedules a metadata refresh when ready.
     *
     * Returning null while compression is pending deliberately publishes text
     * metadata first rather than blocking the main/player looper.
     */
    private fun resolveArtwork(audioBookPlayer: AudioBookPlayer): ByteArray? {
        audioBookPlayer.activeBook?.albumArt?.takeIf { it.isNotEmpty() }?.let { return it }
        val bitmap: Bitmap = audioBookPlayer.artWork ?: return null
        if (cachedArtworkBitmap === bitmap) return cachedArtworkBytes

        cachedArtworkBitmap = bitmap
        cachedArtworkBytes = null
        val generation = ++artworkCompressionGeneration
        artworkCompressionJob?.cancel()
        artworkCompressionJob = serviceScope.launch(Dispatchers.IO) {
            val bytes = try {
                ByteArrayOutputStream().also { stream ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 90, stream)
                }.toByteArray()
            } catch (e: Exception) {
                Log.e(TAG, "Artwork compression failed", e)
                null
            }
            // Complete on the player's looper -- the thread updateMetadataIfChanged() now runs
            // on -- so the artwork cache and the de-dupe keys stay confined to one thread.
            val looper = mediaSession?.player?.applicationLooper ?: Looper.getMainLooper()
            Handler(looper).post {
                if (
                    generation == artworkCompressionGeneration &&
                    audioBookPlayer.artWork === bitmap
                ) {
                    cachedArtworkBytes = bytes
                    lastMediaId = ""
                    updateMetadataIfChanged(audioBookPlayer)
                }
            }
        }
        return null
    }

    /**
     * Called when initialization fails.
     */
    private fun abortWithForeground() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("KrossBooks")
            .setContentText("Could not start playback")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        
        // Only call startForeground if we are on a version that requires it or if we were started as foreground.
        // On Android 14+, we must also specify the type.
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Media Playback",
                NotificationManager.IMPORTANCE_LOW   // silent — still shows in shade
            ).apply {
                description = "KrossBooks playback controls"
                setShowBadge(false)
                setSound(null, null)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }


    /**
     * Wraps the ExoPlayer exposed to the [MediaSession] so transport commands
     * (play / pause / seek-back / seek-forward) coming from the notification,
     * lock screen, or Bluetooth headset are funnelled through [AudioBookPlayer]
     * rather than hitting ExoPlayer directly.
     *
     * - play/pause go through [AudioBookPlayer] which force-persists progress and
     *   last-activity and manages audio focus.
     * - seek-back/forward reuse the chapter-aware [AudioBookPlayer.seekCurrentBookBy]
     *   so a rewind at a chapter boundary rolls into the previous chapter (M4B).
     *
     * All read-only queries (position, duration, state, looper, etc.) pass straight
     * through to the wrapped player, so Media3's notification stays in sync.
     */
    private class AudioBookSessionPlayer(
        wrapped: Player,
        private val audioBookPlayer: AudioBookPlayer
    ) : ForwardingPlayer(wrapped) {

        private fun isCatalogSelection(items: List<MediaItem>): Boolean =
            items.isNotEmpty() && items.all { AndroidAutoCatalog.isBookId(it.mediaId) }

        override fun play() { audioBookPlayer.play() }

        override fun pause() { audioBookPlayer.pause() }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) audioBookPlayer.play() else audioBookPlayer.pause()
        }

        override fun seekBack() { audioBookPlayer.seekCurrentBookBy(-30f) }

        override fun seekForward() { audioBookPlayer.seekCurrentBookBy(30f) }

        // onSetMediaItems() has already loaded the full logical audiobook through
        // AudioBookPlayer. Suppress Media3's follow-up replacement of that queue with the
        // single catalog leaf; physical-file items created by ExoAudioPlayer still pass through.
        override fun setMediaItems(mediaItems: List<MediaItem>) {
            if (!isCatalogSelection(mediaItems)) super.setMediaItems(mediaItems)
        }

        override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
            if (!isCatalogSelection(mediaItems)) super.setMediaItems(mediaItems, resetPosition)
        }

        override fun setMediaItems(
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ) {
            if (!isCatalogSelection(mediaItems)) {
                super.setMediaItems(mediaItems, startIndex, startPositionMs)
            }
        }

        override fun setMediaItem(mediaItem: MediaItem) {
            if (!AndroidAutoCatalog.isBookId(mediaItem.mediaId)) super.setMediaItem(mediaItem)
        }

        override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) {
            if (!AndroidAutoCatalog.isBookId(mediaItem.mediaId)) {
                super.setMediaItem(mediaItem, resetPosition)
            }
        }

        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
            if (!AndroidAutoCatalog.isBookId(mediaItem.mediaId)) {
                super.setMediaItem(mediaItem, startPositionMs)
            }
        }
    }

    /**
     * Media3 1.10.x sends an asynchronously loaded artwork notification back through
     * MediaNotificationManager, which re-evaluates foreground state and can call
     * startForegroundService() from a background-restricted process. Update the
     * already-posted notification directly instead; foreground transitions continue
     * to be decided by [onUpdateNotification].
     */
    @OptIn(UnstableApi::class)
    private inner class AudiobookNotificationProvider : MediaNotification.Provider {
        private val delegate = AudiobookDefaultNotificationProvider()

        @android.annotation.SuppressLint("MissingPermission") // Media-session notifications are exempt.
        override fun createNotification(
            mediaSession: MediaSession,
            mediaButtonPreferences: ImmutableList<CommandButton>,
            actionFactory: MediaNotification.ActionFactory,
            onNotificationChangedCallback: MediaNotification.Provider.Callback,
        ): MediaNotification = delegate.createNotification(
            mediaSession,
            mediaButtonPreferences,
            actionFactory,
        ) { updatedNotification ->
            // MediaNotificationManager normally adds this immediately before posting.
            // Preserve it because this callback intentionally bypasses that manager.
            updatedNotification.notification.extras.putParcelable(
                android.app.Notification.EXTRA_MEDIA_SESSION,
                mediaSession.platformToken,
            )
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(
                updatedNotification.notificationId,
                updatedNotification.notification,
            )
        }

        override fun handleCustomCommand(
            session: MediaSession,
            action: String,
            extras: Bundle,
        ): Boolean = delegate.handleCustomCommand(session, action, extras)

        override fun getNotificationChannelInfo(): MediaNotification.Provider.NotificationChannelInfo =
            delegate.notificationChannelInfo
    }

    @OptIn(UnstableApi::class)
    private inner class AudiobookDefaultNotificationProvider : DefaultMediaNotificationProvider(
        this@Media3PlayerService,   // context
        { NOTIFICATION_ID },        // NotificationIdProvider — must match NOTIFICATION_ID = 1001
        CHANNEL_ID,                 // our channel — must match createNotificationChannel()
        R.string.app_name           // only used if the channel doesn't exist yet (it does)
    ) {
        /**
         * [super.addNotificationActions] adds every button from [mediaButtons] to the
         * [NotificationCompat.Builder] and returns whichever indices it *would* show
         * in compact view. We discard its return value and substitute our own so that
         * compact view always shows the three most useful controls for an audiobook.
         *
         * The button order produced by Media3 for our preference list is:
         *   index 0 → Prev chapter   (session command)
         *   index 1 → Seek back 30 s (player command  — COMMAND_SEEK_BACK)
         *   index 2 → Play / Pause   (auto-inserted by Media3)
         *   index 3 → Seek fwd 30 s  (player command  — COMMAND_SEEK_FORWARD)
         *   index 4 → Next chapter   (session command)
         *
         * Compact indices [1, 2, 3] → ⏪ ▶/⏸ ⏩, which are the controls the user
         * reaches most often. All 5 remain visible in the expanded notification.
         */
        override fun addNotificationActions(
            mediaSession: MediaSession,
            mediaButtons: ImmutableList<CommandButton>,
            builder: NotificationCompat.Builder,
            actionFactory: MediaNotification.ActionFactory
        ): IntArray {
            // Let super populate the builder with all notification actions.
            super.addNotificationActions(mediaSession, mediaButtons, builder, actionFactory)

            // Return our explicit compact-view indices.
            // Guard against an unexpectedly short list (e.g. during startup).
            return when {
                mediaButtons.size >= 5 -> intArrayOf(1, 2, 3)  // ⏪ ▶/⏸ ⏩
                mediaButtons.size >= 3 -> intArrayOf(0, 1, 2)
                else                   -> intArrayOf(0)
            }
        }
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AudiobookshelfServiceEntryPoint {
    fun playback(): AudiobookshelfPlaybackCoordinator
}

/**
 * Keeps Media3's browse commands when adding FrostBooks' chapter controls.
 *
 * [MediaSession.ConnectionResult.AcceptedResultBuilder] supplies library commands by default for a
 * [MediaLibrarySession]. Replacing that default with `DEFAULT_SESSION_COMMANDS` prevents Android
 * Auto from requesting the root and children, leaving its browse screen loading indefinitely.
 */
@OptIn(UnstableApi::class)
internal fun androidAutoSessionCommands() =
    MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
        .buildUpon()
        .add(Media3PlayerService.CMD_PREV_CHAPTER)
        .add(Media3PlayerService.CMD_NEXT_CHAPTER)
        .build()
