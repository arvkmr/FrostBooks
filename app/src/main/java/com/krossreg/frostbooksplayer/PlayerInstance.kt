package com.krossreg.frostbooksplayer

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.Media3PlayerService
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.TtsPlayer
import com.krossreg.frostbooksplayer.core.cast.MediaCastServer
import com.krossreg.frostbooksplayer.core.ReadingActivitySyncCoordinator
import com.krossreg.frostbooksplayer.core.listenread.ListenReadCoordinator
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.PlayListener
import com.krossreg.frostbooksplayer.goodreads.GoodreadsSyncCoordinator
import com.krossreg.frostbooksplayer.storygraph.StoryGraphSyncCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@SuppressLint("StaticFieldLeak")
object PlayerInstance {

    @Volatile
    private var audioBookPlayer: AudioBookPlayer? = null
    @Volatile
    private var ttsPlayer: TtsPlayer? = null
    @Volatile
    private var listenReadCoordinator: ListenReadCoordinator? = null
    var mediaCastServer: MediaCastServer? = null
    private var mContext: Context? = null

    fun isInitialized(): Boolean = audioBookPlayer != null

    fun getInstance(): AudioBookPlayer {
        return audioBookPlayer ?: throw IllegalStateException("PlayerInstance not initialized")
    }

    fun getTtsPlayer(): TtsPlayer {
        if (ttsPlayer == null) {
            val context = mContext ?: throw IllegalStateException("PlayerInstance not initialized")
            ttsPlayer = TtsPlayer(context)
        }
        return ttsPlayer!!
    }

    /** Returns the TTS player only if it has already been created — never
     *  constructs one (which would spin up Cast). Used by the widget to read
     *  narration state without side effects. */
    fun peekTtsPlayer(): TtsPlayer? = ttsPlayer

    fun initialize(
        context: Context,
        bookmarkDao: com.krossreg.frostbooksplayer.core.db.BookmarkDao? = null,
        audioFileDao: com.krossreg.frostbooksplayer.core.db.AudioFileDao? = null,
        audiobookDao: com.krossreg.frostbooksplayer.core.db.AudiobookDao? = null,
        readingActivitySyncCoordinator: ReadingActivitySyncCoordinator? = null
    ) {
        if (audioBookPlayer != null) {
            readingActivitySyncCoordinator?.let { audioBookPlayer?.attachReadingActivitySyncCoordinator(it) }
            return
        }

        mContext = context.applicationContext
        val coordinator = readingActivitySyncCoordinator ?: createReadingActivityCoordinator(mContext!!)
        audioBookPlayer = AudioBookPlayer(mContext!!, bookmarkDao, audioFileDao, audiobookDao, coordinator)
        audioBookPlayer!!.addStateListener { state ->
            if (state === State.PLAYING) {
                // Audiobook playback just started — promote the media service to the
                // foreground. startForegroundService() (unlike startService()) is
                // permitted from the background, so this also works when playback is
                // triggered by a home-screen widget tap while the app has been
                // backgrounded. Plain startService() threw IllegalStateException there,
                // crashing the process the instant audio began (the widget would play
                // for a moment, then die).
                startForegroundPlaybackService()
            }
            val player = audioBookPlayer ?: return@addStateListener
            val coordinator = listenReadCoordinator() ?: return@addStateListener
            val bookId = player.getCurrentBook()?.audioBookId ?: return@addStateListener
            when (state) {
                // STALLED is a streaming hiccup mid-listen, not the end of listening.
                // (The player maps restore-time buffering to PAUSED before it reaches
                // listeners, so a prepared-but-paused restore never looks active.)
                State.PLAYING, State.STALLED -> {
                    // Listen & Read transcription follows active listening even with
                    // the reader closed; the pause-with-reader-closed case cancels it.
                    coordinator.onPlaybackActive(bookId)
                    CoroutineScope(Dispatchers.IO).launch {
                        // The state may have flipped to paused while the linked-ebook
                        // query was in flight; a stale request must not revive work.
                        if (!ListenReadCoordinator.playbackCovers(bookId)) return@launch
                        val book = player.getCurrentBook() ?: return@launch
                        val file = player.getCurrentFile() ?: return@launch
                        val chapterIndex = book.audioFileList.indexOfFirst {
                            it.path == file.path && it.startTimeMs == file.startTimeMs
                        }
                        if (chapterIndex >= 0) {
                            coordinator.scheduleIfLinked(
                                bookId,
                                chapterIndex,
                                (player.getCurrentPosition().coerceAtLeast(0f) * 1_000L).toLong(),
                            )
                        }
                    }
                }
                State.PAUSED, State.READY_TO_PLAY, State.COMPLETED ->
                    coordinator.onPlaybackIdle(bookId)
            }
        }
        audioBookPlayer!!.addPlayListener(object : PlayListener {
            override fun onProgressUpdate(
                file: AudioFile,
                book: AudioBook,
                elapsedTime: Float,
                duration: Float,
                totalElapsedTime: Float,
                totalDuration: Float,
            ) = Unit

            override fun onBookStarted(file: AudioFile, book: AudioBook) {
                val chapterIndex = book.audioFileList.indexOfFirst {
                    it.path == file.path && it.startTimeMs == file.startTimeMs
                }
                if (chapterIndex < 0) return
                // Deliberately does NOT open the playback session: this fires for a
                // prepared-but-paused item during cold-start restore too. Only the
                // state listener (which maps restore buffering to PAUSED) decides
                // whether listening is active; scheduling below stays session-gated.
                CoroutineScope(Dispatchers.IO).launch {
                    val context = mContext ?: return@launch
                    val db = com.krossreg.frostbooksplayer.core.db.AudioDatabase.getDatabase(context)
                    // One shared coordinator so its schedule dedupe and session
                    // gates see the same state as the reader.
                    val coordinator = listenReadCoordinator()
                        ?: ListenReadCoordinator(context, db.getListenReadDao())
                            .also { listenReadCoordinator = it }
                    coordinator.scheduleIfLinked(
                        book.audioBookId,
                        chapterIndex,
                        (file.elapsedSeconds.coerceAtLeast(0f) * 1_000L).toLong(),
                    )
                }
            }
        })
    }

    /** The process-wide Listen & Read coordinator, or null before initialization. */
    private fun listenReadCoordinator(): ListenReadCoordinator? {
        val context = mContext ?: return null
        if (listenReadCoordinator != null) return listenReadCoordinator
        return runCatching {
            val db = com.krossreg.frostbooksplayer.core.db.AudioDatabase.getDatabase(context)
            ListenReadCoordinator(context, db.getListenReadDao())
        }.getOrNull()?.also { listenReadCoordinator = it }
    }

    /** Covers widget/service startup, which bypasses Hilt and previously disabled sync events. */
    private fun createReadingActivityCoordinator(context: Context): ReadingActivitySyncCoordinator? = try {
        val db = com.krossreg.frostbooksplayer.core.db.AudioDatabase.getDatabase(context)
        ReadingActivitySyncCoordinator(
            StoryGraphSyncCoordinator(context, db.getAudioBookDao(), db.getEbookDao(), db.getStoryGraphSyncDao(), db.getActivityEventDao()),
            GoodreadsSyncCoordinator(context, db.getAudioBookDao(), db.getEbookDao(), db.getGoodreadsSyncDao(), db.getActivityEventDao()),
            db.getActivityEventDao()
        )
    } catch (e: Exception) {
        Log.w("PlayerInstance", "Could not initialize reading activity sync", e)
        null
    }

    /**
     * Starts [Media3PlayerService] as a foreground service. Safe to call from the
     * background (e.g. a widget tap, which grants a temporary FGS-start exemption);
     * any failure is swallowed rather than crashing the player thread.
     *
     * @return true when the start was permitted (the service is running or will
     *   start), false when Android rejected it — e.g. a background start without
     *   an exemption. Callers that are about to start playback from the background
     *   must check this: if it is false, a later foreground-service promotion can
     *   throw ForegroundServiceStartNotAllowedException.
     */
    fun startForegroundPlaybackService(): Boolean {
        val context = mContext ?: return false
        return try {
            ContextCompat.startForegroundService(context, Intent(context, Media3PlayerService::class.java))
            true
        } catch (e: Exception) {
            // No background-start exemption available — don't crash. In-process audio
            // keeps playing; we simply don't promote the service to the foreground.
            Log.w("PlayerInstance", "Could not start playback service", e)
            false
        }
    }

    /**
     * Plain service start for the TTS / ebook-reader path. Always invoked from the
     * foreground (the reader is visible), and narration may take longer than the
     * startForegroundService() 5 s deadline to begin, so a plain start is used here.
     */
    fun startService() {
        val context = mContext ?: return
        context.startService(Intent(context, Media3PlayerService::class.java))
    }
}
