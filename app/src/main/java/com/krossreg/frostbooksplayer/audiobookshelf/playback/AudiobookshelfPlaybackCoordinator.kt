package com.krossreg.frostbooksplayer.audiobookshelf.playback

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MimeTypes
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.BuildConfig
import com.krossreg.frostbooksplayer.audiobookshelf.AudiobookshelfInstallId
import com.krossreg.frostbooksplayer.audiobookshelf.api.*
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.*
import com.krossreg.frostbooksplayer.audiobookshelf.download.DefaultAudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.download.safeAbsDownloadName
import com.krossreg.frostbooksplayer.audiobookshelf.sync.AudiobookshelfSyncScheduler
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.db.AudioFileDao
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.RemoteDownloadState
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.PlayListener
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.objects.StateListener
import com.krossreg.frostbooksplayer.core.playback.PlaybackAsset
import com.krossreg.frostbooksplayer.core.playback.PlaybackChapter
import com.krossreg.frostbooksplayer.core.playback.PlaybackManifest
import java.util.LinkedList
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.math.abs

interface AudiobookshelfPlaybackCoordinator {
    val notices: kotlinx.coroutines.flow.SharedFlow<String>
    suspend fun play(book: AudioBook, chapterIndex: Int? = null, allowMeteredOnce: Boolean = false): Boolean
    suspend fun restore(book: AudioBook): Boolean
    suspend fun refreshActiveProgress(): Boolean
    suspend fun syncNow(close: Boolean = false)
}

class DefaultAudiobookshelfPlaybackCoordinator(
    private val context: Context,
    private val player: AudioBookPlayer,
    private val catalog: AudiobookshelfCatalogRepository,
    private val connection: AudiobookshelfConnectionRepository,
    private val api: AudiobookshelfApi,
    private val dao: AudiobookshelfDao,
    private val audioFileDao: AudioFileDao,
    private val audiobookDao: AudiobookDao,
    private val gson: Gson,
    private val activeSessionRegistry: AudiobookshelfActiveSessionRegistry,
) : AudiobookshelfPlaybackCoordinator, PlayListener, StateListener {
    // SupervisorJob + handler: a failure in one listener-launched job (e.g. the
    // external-output reload path) must degrade to a log line, never an unhandled
    // coroutine exception on a scope the UI cannot supervise.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            android.util.Log.e("AudiobookshelfPlayback", "Uncaught coordinator failure", error)
        },
    )
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    override val notices = _notices.asSharedFlow()
    private var active: ActiveSession? = null
    private var periodicSync: Job? = null
    private var pauseSync: Job? = null
    private val syncMutex = Mutex()
    private val loadMutex = Mutex()
    private var lastProgressRefreshKey: Pair<String, String>? = null
    private var lastProgressRefreshAt = 0L

    init {
        player.addPlayListener(this)
        player.addStateListener(this)
        player.attachExternalOutputChangedListener {
            val book = player.activeBook ?: return@attachExternalOutputChangedListener
            if (book.remoteItemId == null) return@attachExternalOutputChangedListener
            val continuePlaying = player.isPlaying()
            scope.launch {
                val ready = if (continuePlaying) {
                    play(book, allowMeteredOnce = true)
                } else {
                    load(book, chapterIndex = null, allowMeteredOnce = true, autoPlay = false)
                }
                if (!ready) {
                    _notices.tryEmit(
                        if (player.isExternalOutputActive()) {
                            "This Audiobookshelf stream cannot be played directly by the selected speaker."
                        } else {
                            "Audiobookshelf playback could not be restored on this device."
                        },
                    )
                }
            }
        }
    }

    override suspend fun play(book: AudioBook, chapterIndex: Int?, allowMeteredOnce: Boolean): Boolean {
        return load(book, chapterIndex, allowMeteredOnce, autoPlay = true)
    }

    override suspend fun restore(book: AudioBook): Boolean = load(
        book = book,
        chapterIndex = null,
        allowMeteredOnce = false,
        autoPlay = false,
    )

    /**
     * Refreshes the already-loaded Audiobookshelf book when the app returns to the foreground.
     * This is deliberately targeted rather than waiting for the much heavier catalog sync.
     */
    override suspend fun refreshActiveProgress(): Boolean = loadMutex.withLock {
        val book = player.activeBook ?: return@withLock false
        val profileId = book.remoteProfileId ?: return@withLock false
        val itemId = book.remoteItemId ?: return@withLock false
        val refreshed = refreshServerProgress(profileId, itemId, skipIfJustRefreshed = true)
        if (!refreshed.serverAccepted) return@withLock false

        val globalSeconds = refreshed.progress?.currentTimeSeconds ?: return@withLock false
        active?.takeIf { it.profileId == profileId && it.itemId == itemId }
            ?.applyServerProgress(globalSeconds)
        withContext(Dispatchers.Main) {
            player.applyExternalProgress(globalSeconds.toFloat())
        }
        true
    }

    private suspend fun load(
        book: AudioBook,
        chapterIndex: Int?,
        allowMeteredOnce: Boolean,
        autoPlay: Boolean,
    ): Boolean = loadMutex.withLock {
        loadUnlocked(book, chapterIndex, allowMeteredOnce, autoPlay)
    }

    private suspend fun loadUnlocked(
        book: AudioBook,
        chapterIndex: Int?,
        allowMeteredOnce: Boolean,
        autoPlay: Boolean,
    ): Boolean {
        val profileId = book.remoteProfileId ?: return false
        val itemId = book.remoteItemId ?: return false
        active?.let { syncNow(close = true) }

        // Progress is the first network read for a book. In particular, do this before the
        // downloaded-copy fast path so local media resumes at a position recorded by another
        // device instead of immediately restoring the stale on-device checkpoint.
        val refreshedProgress = refreshServerProgress(profileId, itemId)
        // SAF probing performs binder IPC per track. Callers reach this from the main
        // thread (mini-player, player screen, restore paths), so keep every round-trip
        // off it — a 30-track book would otherwise stall the UI 30+ times.
        val (downloadedTracks, downloadedChapters) = withContext(Dispatchers.IO) {
            val tracks = recoverDownloadedTrackUris(
                profileId,
                itemId,
                dao.tracks(profileId, itemId),
            )
            tracks to dao.chapters(profileId, itemId)
        }
        val hasCompleteLocalMapping = downloadedTracks.isNotEmpty() &&
            downloadedTracks.all { !it.localDocumentUri.isNullOrBlank() }
        val localFilesReadable = hasCompleteLocalMapping && withContext(Dispatchers.IO) {
            downloadedTracks.all { track ->
                runCatching {
                    context.contentResolver.openFileDescriptor(android.net.Uri.parse(track.localDocumentUri), "r")
                        ?.use { true } ?: false
                }.getOrDefault(false)
            }
        }
        if (hasCompleteLocalMapping && !localFilesReadable) {
            audiobookDao.updateRemoteAvailability(
                profileId,
                itemId,
                MediaAvailability.UNAVAILABLE,
                RemoteDownloadState.FAILED,
            )
            _notices.tryEmit("The Audiobookshelf download folder is no longer available. Choose a new folder in Settings.")
        }
        if (
            localFilesReadable &&
            downloadedChapters.isNotEmpty()
        ) {
            val manifest = PlaybackManifest(
                assets = downloadedTracks.map { track ->
                    PlaybackAsset(
                        id = "abs-local:$profileId:$itemId:${track.trackIndex}",
                        uri = track.localDocumentUri!!,
                        startSeconds = track.startOffsetSeconds,
                        durationSeconds = track.durationSeconds,
                        mimeType = track.mimeType,
                    )
                },
                chapters = downloadedChapters.map { chapter ->
                    PlaybackChapter(
                        chapter.chapterIndex,
                        chapter.title,
                        chapter.startSeconds,
                        chapter.endSeconds,
                        chapter.logicalLocator,
                    )
                },
                durationSeconds = downloadedTracks.maxOf { it.startOffsetSeconds + it.durationSeconds },
            )
            val global = refreshedProgress.progress?.currentTimeSeconds
                ?: dao.progress(profileId, itemId)?.currentTimeSeconds
                ?: 0.0
            val resolvedBook = logicalBook(book, manifest, global, chapterIndex)
            active = ActiveSession(
                profileId,
                itemId,
                UUID.randomUUID().toString(),
                manifest.durationSeconds,
                global,
                manifest,
                displayTitle = book.name,
                displayAuthor = book.author,
                downloaded = true,
            )
            return withContext(Dispatchers.Main) {
                if (autoPlay) player.play(resolvedBook, manifest)
                else player.restoreRemoteBook(resolvedBook, manifest)
            }
        }
        if (!allowMeteredOnce && context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true) {
            val policy = context.getSharedPreferences("abs_preferences", Context.MODE_PRIVATE)
                .getString("metered_streaming", "ASK")
            if (policy != "ALWAYS") {
                _notices.tryEmit(if (policy == "NEVER") "Streaming from Audiobookshelf is disabled on metered networks." else "Confirm metered streaming before playing this book.")
                return false
            }
        }
        // The streaming tail is the only phase that performs uncached network calls.
        // play()/restore() promise failures via `false`, never via exceptions: several
        // callers run them on Main.immediate coroutines (mini-player, player screen)
        // and an uncaught SocketTimeoutException there kills the process — doubly so
        // when the user has already navigated away and the coroutine is cancelling.
        var activatedSessionId: String? = null
        val started = runCatching {
            catalog.refreshExpandedItem(profileId, itemId)
            val selectedProgress = refreshedProgress.progress ?: dao.progress(profileId, itemId)
            val forceDirect = player.isExternalOutputActive()
            val request = AbsPlayRequestDto(
                forceDirectPlay = forceDirect,
                supportedMimeTypes = SUPPORTED_AUDIO_MIME_TYPES,
                deviceInfo = deviceInfo(),
            )
            val (config, session) = connection.authorized { config ->
                config to api.startPlayback(config, itemId, request)
            }
            val sessionId = session.id.ifBlank { session.sessionId }
            require(sessionId.isNotBlank()) { "Audiobookshelf returned an invalid playback session" }
            val manifest = buildManifest(config, sessionId, profileId, itemId, session)
            if (forceDirect && (session.playMethod != PLAY_METHOD_DIRECT || manifest.assets.any { it.requestHeaders.isNotEmpty() })) {
                runCatching { connection.authorized { api.closeSession(it, sessionId) } }
                throw StreamUnavailableException("This server requires transcoding or private proxy headers. Use device playback or a downloaded copy.")
            }
            val global = selectedProgress?.currentTimeSeconds ?: session.currentTime
            val resolvedBook = logicalBook(book, manifest, global, chapterIndex)
            val activeSession = ActiveSession(
                profileId = profileId,
                itemId = itemId,
                sessionId = sessionId,
                duration = manifest.durationSeconds,
                globalSeconds = global,
                manifest = manifest,
            )
            activeSessionRegistry.activate(sessionId)
            activatedSessionId = sessionId
            dao.upsertSession(activeSession.entity(session.playMethod.toString()))
            active?.takeUnless { it.downloaded }?.let { activeSessionRegistry.deactivate(it.sessionId) }
            active = activeSession
            withContext(Dispatchers.Main) {
                if (autoPlay) player.play(resolvedBook, manifest)
                else player.restoreRemoteBook(resolvedBook, manifest)
            }
        }
        when (val error = started.exceptionOrNull()) {
            null -> {
                if (!started.getOrThrow()) {
                    syncNow(close = true)
                    return false
                }
                return true
            }
            is kotlinx.coroutines.CancellationException -> throw error
            else -> {
                activatedSessionId?.let { activeSessionRegistry.deactivate(it) }
                if (error is StreamUnavailableException || error is IllegalArgumentException) {
                    _notices.tryEmit(error.message ?: "Audiobookshelf playback is unavailable.")
                } else {
                    _notices.tryEmit(streamErrorMessage(error))
                }
                return false
            }
        }
    }

    /** Maps transport failures to wording that distinguishes them from auth problems. */
    private fun streamErrorMessage(error: Throwable): String {
        val causes = generateSequence(error) { it.cause }
        return when {
            causes.any { it is java.net.UnknownHostException } -> "Could not resolve the Audiobookshelf server address."
            causes.any { it is java.net.ConnectException } -> "The Audiobookshelf server refused the connection."
            causes.any { it is java.net.SocketTimeoutException } -> "Could not reach the Audiobookshelf server (connection timed out)."
            else -> "Audiobookshelf playback failed: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private class StreamUnavailableException(message: String) : java.io.IOException(message)

    /**
     * Repairs a downloaded book whose Room association was lost while its SAF files remained.
     * The download layout is deterministic, so discovery is read-only and does not require a
     * second download or direct filesystem access.
     */
    private suspend fun recoverDownloadedTrackUris(
        profileId: String,
        itemId: String,
        tracks: List<AbsAudioTrackEntity>,
    ): List<AbsAudioTrackEntity> {
        if (tracks.isEmpty() || tracks.all { !it.localDocumentUri.isNullOrBlank() }) return tracks
        val storedTree = context.getSharedPreferences(
            DefaultAudiobookshelfDownloadCoordinator.PREFERENCES,
            Context.MODE_PRIVATE,
        ).getString(DefaultAudiobookshelfDownloadCoordinator.DOWNLOAD_TREE_PREFERENCE, null)
            ?: return tracks
        val treeUri = android.net.Uri.parse(storedTree)
        val readableGrant = context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isReadPermission
        }
        if (!readableGrant) return tracks

        val item = dao.item(profileId, itemId) ?: return tracks
        val tree = DocumentFile.fromTreeUri(context, treeUri) ?: return tracks
        val authorFolder = tree.findFile(
            safeAbsDownloadName(item.authorName.ifBlank { "Unknown author" }),
        )?.takeIf(DocumentFile::isDirectory) ?: return tracks
        val itemFolder = authorFolder.findFile(
            safeAbsDownloadName("${item.title}-${item.itemId.take(8)}"),
        )?.takeIf(DocumentFile::isDirectory) ?: return tracks
        val recovered = tracks.map { track ->
            if (!track.localDocumentUri.isNullOrBlank()) track
            else {
                val filename = safeAbsDownloadName(
                    "${(track.trackIndex + 1).toString().padStart(3, '0')}-${track.filename.ifBlank { "Track.audio" }}",
                )
                val document = itemFolder.findFile(filename)?.takeIf(DocumentFile::isFile)
                track.copy(localDocumentUri = document?.uri?.toString())
            }
        }
        if (recovered.any { it.localDocumentUri.isNullOrBlank() }) return tracks

        dao.upsertTracks(recovered)
        audiobookDao.updateRemoteAvailability(
            profileId,
            itemId,
            MediaAvailability.ON_DEVICE,
            RemoteDownloadState.DOWNLOADED,
        )
        return recovered
    }

    private suspend fun refreshServerProgress(
        profileId: String,
        itemId: String,
        skipIfJustRefreshed: Boolean = false,
    ): ProgressRefresh {
        val now = System.currentTimeMillis()
        if (
            skipIfJustRefreshed &&
            lastProgressRefreshKey == (profileId to itemId) &&
            now - lastProgressRefreshAt < FOREGROUND_REFRESH_DEBOUNCE_MS
        ) {
            return ProgressRefresh(dao.progress(profileId, itemId), serverAccepted = false)
        }

        val stored = dao.progress(profileId, itemId)
        val server = runCatching {
            connection.authorized { api.progress(it, itemId) }
        }.getOrNull()
        lastProgressRefreshKey = profileId to itemId
        lastProgressRefreshAt = System.currentTimeMillis()

        val selected = chooseProgress(stored, server)
        selected?.let { dao.upsertProgress(it.copy(profileId = profileId, itemId = itemId)) }
        // Arbitration is deliberately single-clock: localDirtyAt (device) is only ever
        // compared against serverLastUpdate as locally captured, never against the
        // server's own lastUpdate. Comparing across clock domains let skew silently
        // flip the winner between devices.
        val serverAccepted = server != null && (stored == null || stored.localDirtyAt == 0L)
        if (serverAccepted && selected != null) {
            persistCoreProgress(profileId, itemId, selected)
        }
        return ProgressRefresh(selected, serverAccepted)
    }

    /** Keep Room's core audiobook rows aligned with the ABS checkpoint used by playback. */
    private suspend fun persistCoreProgress(
        profileId: String,
        itemId: String,
        progress: AbsProgressEntity,
    ) {
        val joined = audiobookDao.getAudioBookByRemoteItem(profileId, itemId) ?: return
        val chapters = dao.chapters(profileId, itemId)
        if (chapters.isEmpty()) return
        val selected = chapters.lastOrNull { progress.currentTimeSeconds >= it.startSeconds }
            ?: chapters.first()
        joined.book.currentIndex = selected.chapterIndex
        joined.book.isFinished = progress.finished
        val chapterByLocator = chapters.associateBy(AbsChapterEntity::logicalLocator)
        val updatedFiles = joined.bookFiles.map { file ->
            val chapter = chapterByLocator[file.path]
                ?: chapters.getOrNull(file.index ?: -1)
                ?: return@map file
            file.copy(
                elapsedSeconds = (progress.currentTimeSeconds - chapter.startSeconds)
                    .coerceIn(0.0, chapter.endSeconds - chapter.startSeconds)
                    .toFloat(),
            )
        }
        audiobookDao.updateBookAndFiles(joined.book, updatedFiles)
    }

    private fun chooseProgress(local: AbsProgressEntity?, server: AbsProgressDto?): AbsProgressEntity? {
        if (server == null) return local
        // Server state is accepted only when no unsynced local edits are pending
        // (localDirtyAt == 0). Both fields are device-clock readings, so clock skew
        // between server and device cannot flip the winner. Local edits upload within
        // one periodic sync, after which the server becomes authoritative again.
        if (local == null || local.localDirtyAt == 0L) {
            if (local != null && server.currentTime + 30.0 < local.currentTimeSeconds) {
                _notices.tryEmit("Audiobookshelf has a newer position that rewinds this book. Your previous position is available as an undo checkpoint.")
            }
            return AbsProgressEntity(
                profileId = local?.profileId.orEmpty(),
                itemId = local?.itemId.orEmpty(),
                currentTimeSeconds = server.currentTime,
                durationSeconds = server.duration,
                ebookProgress = server.ebookProgress,
                finished = server.isFinished,
                serverLastUpdate = System.currentTimeMillis(),
                undoCurrentTimeSeconds = local?.currentTimeSeconds?.takeIf { server.currentTime + 30.0 < it },
                undoCapturedAt = System.currentTimeMillis().takeIf { local != null && server.currentTime + 30.0 < it },
            )
        }
        return local
    }

    private data class ProgressRefresh(
        val progress: AbsProgressEntity?,
        val serverAccepted: Boolean,
    )

    private fun buildManifest(
        config: AbsServerConfig,
        sessionId: String,
        profileId: String,
        itemId: String,
        session: AbsPlaybackSessionDto,
    ): PlaybackManifest {
        val base = config.baseUrl.trimEnd('/')
        val isDirect = session.playMethod == PLAY_METHOD_DIRECT
        val headers = if (isDirect) emptyMap() else buildMap {
            putAll(config.customHeaders)
            config.accessToken?.let { put("Authorization", "Bearer $it") }
        }
        val tracks = session.audioTracks.orEmpty().sortedBy { it.index }
        require(tracks.isNotEmpty()) { "Audiobookshelf returned no playable audio tracks" }
        val assets = tracks.map { track ->
            val uri = if (isDirect) {
                "$base/public/session/$sessionId/track/${track.index}"
            } else {
                "$base/${track.contentUrl.orEmpty().trimStart('/')}"
            }
            requireSameOrigin(config.baseUrl, uri)
            PlaybackAsset(
                id = "abs-session:$sessionId:${track.index}",
                uri = uri,
                startSeconds = track.startOffset,
                durationSeconds = track.duration,
                mimeType = if (session.playMethod == PLAY_METHOD_TRANSCODE) MimeTypes.APPLICATION_M3U8 else track.mimeType,
                requestHeaders = headers,
            )
        }
        val duration = session.duration.takeIf { it > 0.0 } ?: assets.maxOf(PlaybackAsset::endSeconds)
        val remoteChapters = session.chapters.orEmpty().ifEmpty {
            listOf(AbsChapterDto(id = 0, start = 0.0, end = duration, title = "Full book"))
        }
        val chapters = remoteChapters.mapIndexed { index, chapter ->
            PlaybackChapter(
                index = index,
                title = chapter.titleOrEmpty().ifBlank { "Chapter ${index + 1}" },
                startSeconds = chapter.start,
                endSeconds = chapter.end.takeIf { it > chapter.start } ?: duration,
                logicalLocator = "abs://$profileId/$itemId/chapter/$index",
            )
        }
        return PlaybackManifest(assets, chapters, duration)
    }

    private fun logicalBook(
        original: AudioBook,
        manifest: PlaybackManifest,
        globalSeconds: Double,
        requestedChapter: Int?,
    ): AudioBook {
        val files = manifest.chapters.map { chapter ->
            AudioFile(
                id = chapter.index.toLong(),
                index = chapter.index,
                path = chapter.logicalLocator,
                name = chapter.title,
                durationinSecs = (chapter.endSeconds - chapter.startSeconds).toFloat(),
                elapsedSeconds = (globalSeconds - chapter.startSeconds)
                    .coerceIn(0.0, chapter.endSeconds - chapter.startSeconds).toFloat(),
                audioBookId = original.audioBookId,
                artist = original.author,
                album = original.name,
                cover = original.albumArt,
                size = 0L,
            )
        }
        val index = requestedChapter?.coerceIn(0, files.lastIndex)
            ?: manifest.chapterFor(globalSeconds).index.coerceIn(0, files.lastIndex)
        return original.copy(currentIndex = index, audioFileList = LinkedList(files))
    }

    override fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float,
        totalElapsedTime: Float,
        totalDuration: Float,
    ) {
        val session = active ?: return
        if (book.remoteItemId != session.itemId) return
        val now = System.currentTimeMillis()
        if (totalElapsedTime == session.globalSeconds.toFloat() && !player.isPlaying()) return
        val seekDetected = session.updateProgress(
            totalElapsedTime.toDouble().coerceIn(0.0, session.duration),
            now,
            player.isPlaying(),
        )
        val chapter = session.manifest.chapterFor(session.globalSeconds)
        val finished = session.globalSeconds >= session.duration - 1.0
        // Ticks arrive roughly every 500 ms; persisting each one meant 4-6 Room
        // transactions per second plus invalidation churn on every audiobooks
        // observer. The in-memory ActiveSession is the tick-level source of truth;
        // Room only needs a checkpoint often enough to survive process death.
        val dueForPersistence = seekDetected ||
            finished ||
            now - session.lastPersistedAt >= PROGRESS_PERSIST_INTERVAL_MS
        if (dueForPersistence) {
            session.lastPersistedAt = now
            scope.launch {
                audioFileDao.updateProgress(book.audioBookId, chapter.logicalLocator, 0L, (session.globalSeconds - chapter.startSeconds).toFloat())
                val existing = dao.progress(session.profileId, session.itemId)
                dao.upsertProgress(
                    existing?.copy(
                        currentTimeSeconds = session.globalSeconds,
                        durationSeconds = session.duration,
                        finished = finished,
                        localDirtyAt = now,
                    ) ?: AbsProgressEntity(
                        profileId = session.profileId,
                        itemId = session.itemId,
                        currentTimeSeconds = session.globalSeconds,
                        durationSeconds = session.duration,
                        finished = finished,
                        localDirtyAt = now,
                    ),
                )
                if (!session.downloaded) dao.upsertSession(session.entity("REMOTE"))
            }
        }
        if (seekDetected) scope.launch { syncNow(close = false) }
        if (finished) scope.launch { syncNow(close = true) }
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        if (book.remoteItemId != active?.itemId) return
        active?.markPlaying()
        startPeriodicSync()
    }

    override fun onStateChanged(state: State) {
        if (active == null) return
        if (state == State.PLAYING) {
            active?.markPlaying()
            startPeriodicSync()
        } else if (state == State.PAUSED || state == State.COMPLETED) {
            // Only deliberate stops sync to the server. STALLED and READY_TO_PLAY are
            // transient flaps (buffering, chapter boundaries); answering them with
            // network calls amplifies exactly the connectivity trouble that caused them.
            periodicSync?.cancel()
            pauseSync?.cancel()
            pauseSync = scope.launch {
                delay(SYNC_ON_PAUSE_DEBOUNCE_MS)
                if (active != null && !player.isPlaying()) syncNow(close = false)
            }
        } else {
            periodicSync?.cancel()
        }
    }

    private fun startPeriodicSync() {
        if (periodicSync?.isActive == true) return
        periodicSync = scope.launch {
            while (isActive && active != null) {
                val metered = context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
                delay(if (metered) 60_000L else 15_000L)
                syncNow(close = false)
            }
        }
    }

    override suspend fun syncNow(close: Boolean) = syncMutex.withLock {
        val session = active ?: return@withLock
        val now = System.currentTimeMillis()
        session.captureListeningTime(now, keepRunning = player.isPlaying())
        val payload = session.syncPayload()
        val revision = session.progressRevision
        val stored = dao.progress(session.profileId, session.itemId)
        // A restored or already-synced paused session has nothing to upload. Sending
        // its stale checkpoint here would overwrite another device before load reads it.
        val needsUpload = revision != session.syncedRevision ||
            payload.timeListened > 0L || (stored?.localDirtyAt ?: 0L) != 0L
        val localPayload = if (session.downloaded && needsUpload) {
            session.localSyncPayload(deviceInfo(), now)
        } else {
            null
        }
        val syncResult = runCatching {
            if (session.downloaded && needsUpload) {
                connection.authorized {
                    api.syncLocalSession(
                        it,
                        checkNotNull(localPayload),
                    )
                }
            } else if (!session.downloaded) {
                if (needsUpload) connection.authorized { api.syncSession(it, session.sessionId, payload) }
                if (close) connection.authorized { api.closeSession(it, session.sessionId) }
            }
        }
        if (syncResult.isSuccess) {
            session.acknowledgeListeningTime(payload.timeListened)
            session.syncedRevision = revision
            if (session.downloaded && needsUpload) {
                // A live success supersedes anything queued while the server was unreachable.
                // Leaving those rows behind would replay an older position later.
                dao.deletePendingPlaybackProgress(session.profileId, session.itemId)
            }
            val existing = dao.progress(session.profileId, session.itemId)
            if (needsUpload) dao.upsertProgress(
                existing?.copy(
                    currentTimeSeconds = session.globalSeconds,
                    durationSeconds = session.duration,
                    finished = session.globalSeconds >= session.duration - 1.0,
                    serverLastUpdate = now,
                    localDirtyAt = 0L,
                ) ?: AbsProgressEntity(
                        session.profileId,
                        session.itemId,
                        session.globalSeconds,
                        session.duration,
                        finished = session.globalSeconds >= session.duration - 1.0,
                        serverLastUpdate = now,
                    ),
            )
            if (close) {
                if (!session.downloaded) dao.deleteSession(session.sessionId)
                activeSessionRegistry.deactivate(session.sessionId)
                active = null
                periodicSync?.cancel()
            } else if (!session.downloaded) dao.upsertSession(session.entity("REMOTE"))
        } else if (session.downloaded) {
            android.util.Log.w(
                TAG,
                "Downloaded progress sync failed for item ${session.itemId}",
                syncResult.exceptionOrNull(),
            )
            dao.replacePendingPlaybackProgress(
                AbsPendingMutationEntity(
                    profileId = session.profileId,
                    itemId = session.itemId,
                    mutationType = "LOCAL_SESSION_SYNC",
                    payloadJson = gson.toJson(checkNotNull(localPayload)),
                ),
            )
            // Keep retrying after playback is paused or the process is reclaimed. The unique
            // work policy coalesces repeated 15-second failures into one retry chain.
            runCatching { AudiobookshelfSyncScheduler.retryProgress(context) }
                .onFailure { android.util.Log.w(TAG, "Unable to schedule progress retry", it) }
            if (close && session.downloaded) {
                active = null
                periodicSync?.cancel()
            }
        } else {
            // The unfinished-session row is the retry queue. Keeping the accumulated delta in
            // one place avoids double-counting it through both this row and a pending mutation.
            if (close) session.closeAfterSync = true
            dao.upsertSession(session.entity("REMOTE"))
        }
    }

    private fun deviceInfo(): AbsDeviceInfoDto = AbsDeviceInfoDto(
        clientVersion = BuildConfig.VERSION_NAME,
        // A random per-install id rather than ANDROID_ID: the server only needs a stable handle
        // to group sessions by device, and a platform identifier leaving the device is a Play
        // Data safety declaration this app has no reason to take on. See AudiobookshelfInstallId.
        // Still defensive -- storage trouble must not take playback down with it.
        deviceId = runCatching { AudiobookshelfInstallId.get(context) }.getOrNull().orEmpty(),
        deviceName = Build.DEVICE,
        manufacturer = Build.MANUFACTURER,
        model = Build.MODEL,
        sdkVersion = Build.VERSION.SDK_INT,
    )

    private fun requireSameOrigin(base: String, target: String) {
        val left = base.toHttpUrl()
        val right = target.toHttpUrl()
        require(left.scheme == right.scheme && left.host == right.host && left.port == right.port) {
            "Audiobookshelf returned a cross-origin playback URL"
        }
    }

    private data class ActiveSession(
        val profileId: String,
        val itemId: String,
        val sessionId: String,
        val duration: Double,
        var globalSeconds: Double,
        val manifest: PlaybackManifest,
        val displayTitle: String = "",
        val displayAuthor: String = "",
        var progressRevision: Long = 0L,
        var syncedRevision: Long = 0L,
        var timeListened: Long = 0L,
        var acknowledgedTimeListening: Long = 0L,
        var lastListenMark: Long? = null,
        var listeningRemainderMillis: Long = 0L,
        var lastProgressAt: Long = System.currentTimeMillis(),
        var lastPersistedAt: Long = 0L,
        val startTime: Double = globalSeconds,
        val startedAt: Long = System.currentTimeMillis(),
        var closeAfterSync: Boolean = false,
        val downloaded: Boolean = false,
    ) {
        @Synchronized fun markPlaying(now: Long = System.currentTimeMillis()) {
            if (lastListenMark == null) lastListenMark = now
        }

        @Synchronized fun captureListeningTime(now: Long, keepRunning: Boolean) {
            lastListenMark?.let { startedAt ->
                listeningRemainderMillis += (now - startedAt).coerceAtLeast(0L)
                timeListened += listeningRemainderMillis / 1000L
                listeningRemainderMillis %= 1000L
            }
            lastListenMark = now.takeIf { keepRunning }
        }

        @Synchronized fun updateProgress(value: Double, now: Long, playing: Boolean): Boolean {
            val expected = globalSeconds + if (playing) (now - lastProgressAt).coerceAtLeast(0L) / 1000.0 else 0.0
            val seekDetected = abs(value - expected) > 5.0
            captureListeningTime(now, keepRunning = playing)
            if (globalSeconds != value) progressRevision++
            globalSeconds = value
            lastProgressAt = now
            return seekDetected
        }

        @Synchronized fun applyServerProgress(value: Double, now: Long = System.currentTimeMillis()) {
            globalSeconds = value.coerceIn(0.0, duration)
            lastProgressAt = now
        }

        @Synchronized fun syncPayload() = AbsSessionSyncDto(globalSeconds, timeListened, duration)

        @Synchronized fun localSyncPayload(deviceInfo: AbsDeviceInfoDto, now: Long) =
            AbsLocalSessionDto(
                id = sessionId,
                libraryItemId = itemId,
                displayTitle = displayTitle,
                displayAuthor = displayAuthor,
                duration = duration,
                deviceInfo = deviceInfo,
                timeListening = acknowledgedTimeListening + timeListened,
                startTime = startTime,
                currentTime = globalSeconds,
                startedAt = startedAt,
                updatedAt = now,
            )

        @Synchronized fun acknowledgeListeningTime(seconds: Long) {
            acknowledgedTimeListening += seconds
            timeListened = (timeListened - seconds).coerceAtLeast(0L)
        }

        @Synchronized fun entity(method: String) = AbsPlaybackSessionEntity(
            sessionId = sessionId,
            profileId = profileId,
            itemId = itemId,
            currentTimeSeconds = globalSeconds,
            timeListenedSeconds = timeListened,
            durationSeconds = duration,
            playMethod = method,
            closeAfterSync = closeAfterSync,
        )
    }

    companion object {
        private const val TAG = "AudiobookshelfPlayback"
        private const val PLAY_METHOD_DIRECT = 0
        private const val PLAY_METHOD_TRANSCODE = 2
        private const val FOREGROUND_REFRESH_DEBOUNCE_MS = 1_000L
        private const val PROGRESS_PERSIST_INTERVAL_MS = 10_000L
        private const val SYNC_ON_PAUSE_DEBOUNCE_MS = 2_000L
        private val SUPPORTED_AUDIO_MIME_TYPES = listOf(
            MimeTypes.AUDIO_MPEG,
            MimeTypes.AUDIO_MP4,
            MimeTypes.AUDIO_AAC,
            MimeTypes.AUDIO_FLAC,
            MimeTypes.AUDIO_OGG,
            MimeTypes.AUDIO_OPUS,
            MimeTypes.AUDIO_WAV,
            MimeTypes.AUDIO_WEBM,
            "audio/x-m4a",
            "audio/x-wav",
        )
    }
}
