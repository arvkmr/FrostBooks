package com.krossreg.frostbooksplayer.audiobookshelf.playback

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings
import androidx.media3.common.MimeTypes
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.BuildConfig
import com.krossreg.frostbooksplayer.audiobookshelf.api.*
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.*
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    override val notices = _notices.asSharedFlow()
    private var active: ActiveSession? = null
    private var periodicSync: Job? = null
    private val syncMutex = Mutex()
    private val loadMutex = Mutex()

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
        val downloadedTracks = dao.tracks(profileId, itemId)
        val downloadedChapters = dao.chapters(profileId, itemId)
        val hasCompleteLocalMapping = downloadedTracks.isNotEmpty() &&
            downloadedTracks.all { !it.localDocumentUri.isNullOrBlank() }
        val localFilesReadable = hasCompleteLocalMapping && downloadedTracks.all { track ->
            runCatching {
                context.contentResolver.openFileDescriptor(android.net.Uri.parse(track.localDocumentUri), "r")
                    ?.use { true } ?: false
            }.getOrDefault(false)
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
            val global = dao.progress(profileId, itemId)?.currentTimeSeconds ?: 0.0
            val resolvedBook = logicalBook(book, manifest, global, chapterIndex)
            active = ActiveSession(
                profileId,
                itemId,
                "offline:$profileId:$itemId",
                manifest.durationSeconds,
                global,
                manifest,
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
        catalog.refreshExpandedItem(profileId, itemId)
        val serverProgress = connection.authorized { api.progress(it, itemId) }
        val storedProgress = dao.progress(profileId, itemId)
        val selectedProgress = chooseProgress(storedProgress, serverProgress)
        selectedProgress?.let {
            dao.upsertProgress(it.copy(profileId = profileId, itemId = itemId))
        }
        val forceDirect = player.isExternalOutputActive()
        val request = AbsPlayRequestDto(
            forceDirectPlay = forceDirect,
            supportedMimeTypes = SUPPORTED_AUDIO_MIME_TYPES,
            deviceInfo = deviceInfo(),
        )
        val config = connection.authorizedConfig()
        val session = connection.authorized { api.startPlayback(it, itemId, request) }
        val sessionId = session.id.ifBlank { session.sessionId }
        require(sessionId.isNotBlank()) { "Audiobookshelf returned an invalid playback session" }
        val manifest = buildManifest(config, sessionId, profileId, itemId, session)
        if (forceDirect && (session.playMethod != PLAY_METHOD_DIRECT || manifest.assets.any { it.requestHeaders.isNotEmpty() })) {
            runCatching { connection.authorized { api.closeSession(it, sessionId) } }
            _notices.tryEmit("This server requires transcoding or private proxy headers. Use device playback or a downloaded copy.")
            return false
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
        try {
            dao.upsertSession(activeSession.entity(session.playMethod.toString()))
        } catch (error: Exception) {
            activeSessionRegistry.deactivate(sessionId)
            throw error
        }
        active?.takeUnless { it.downloaded }?.let { activeSessionRegistry.deactivate(it.sessionId) }
        active = activeSession
        val started = withContext(Dispatchers.Main) {
            if (autoPlay) player.play(resolvedBook, manifest)
            else player.restoreRemoteBook(resolvedBook, manifest)
        }
        if (!started) {
            syncNow(close = true)
            return false
        }
        return true
    }

    private fun chooseProgress(local: AbsProgressEntity?, server: AbsProgressDto?): AbsProgressEntity? {
        if (server == null) return local
        if (local == null || server.lastUpdate >= local.localDirtyAt) {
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
                serverLastUpdate = server.lastUpdate,
                undoCurrentTimeSeconds = local?.currentTimeSeconds?.takeIf { server.currentTime + 30.0 < it },
                undoCapturedAt = System.currentTimeMillis().takeIf { local != null && server.currentTime + 30.0 < local.currentTimeSeconds },
            )
        }
        return local
    }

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
                title = chapter.title.ifBlank { "Chapter ${index + 1}" },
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
        val seekDetected = session.updateProgress(
            totalElapsedTime.toDouble().coerceIn(0.0, session.duration),
            System.currentTimeMillis(),
            player.isPlaying(),
        )
        val chapter = session.manifest.chapterFor(session.globalSeconds)
        scope.launch {
            audioFileDao.updateProgress(book.audioBookId, chapter.logicalLocator, 0L, (session.globalSeconds - chapter.startSeconds).toFloat())
            val existing = dao.progress(session.profileId, session.itemId)
            dao.upsertProgress(
                existing?.copy(
                    currentTimeSeconds = session.globalSeconds,
                    durationSeconds = session.duration,
                    finished = session.globalSeconds >= session.duration - 1.0,
                    localDirtyAt = System.currentTimeMillis(),
                ) ?: AbsProgressEntity(
                        profileId = session.profileId,
                        itemId = session.itemId,
                        currentTimeSeconds = session.globalSeconds,
                        durationSeconds = session.duration,
                        finished = session.globalSeconds >= session.duration - 1.0,
                        localDirtyAt = System.currentTimeMillis(),
                    ),
            )
            if (!session.downloaded) dao.upsertSession(session.entity("REMOTE"))
        }
        if (seekDetected) scope.launch { syncNow(close = false) }
        if (session.globalSeconds >= session.duration - 1.0) scope.launch { syncNow(close = true) }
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
        }
        else {
            periodicSync?.cancel()
            scope.launch { syncNow(close = false) }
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
        val success = runCatching {
            if (session.downloaded) {
                connection.authorized {
                    api.updateProgress(
                        it,
                        session.itemId,
                        AbsProgressUpdateDto(
                            currentTime = session.globalSeconds,
                            duration = session.duration,
                            isFinished = session.globalSeconds >= session.duration - 1.0,
                        ),
                    )
                }
            } else {
                connection.authorized { api.syncSession(it, session.sessionId, payload) }
                if (close) connection.authorized { api.closeSession(it, session.sessionId) }
            }
        }.isSuccess
        if (success) {
            session.acknowledgeListeningTime(payload.timeListened)
            val existing = dao.progress(session.profileId, session.itemId)
            dao.upsertProgress(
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
            dao.enqueueMutation(
                AbsPendingMutationEntity(
                    profileId = session.profileId,
                    itemId = session.itemId,
                    mutationType = "PROGRESS_UPDATE",
                    payloadJson = gson.toJson(mapOf("sessionId" to session.sessionId, "currentTime" to session.globalSeconds, "timeListened" to session.timeListened, "duration" to session.duration)),
                ),
            )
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
        deviceId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID),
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
        var timeListened: Long = 0L,
        var lastListenMark: Long? = null,
        var listeningRemainderMillis: Long = 0L,
        var lastProgressAt: Long = System.currentTimeMillis(),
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
            globalSeconds = value
            lastProgressAt = now
            return seekDetected
        }

        @Synchronized fun syncPayload() = AbsSessionSyncDto(globalSeconds, timeListened, duration)

        @Synchronized fun acknowledgeListeningTime(seconds: Long) {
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
        private const val PLAY_METHOD_DIRECT = 0
        private const val PLAY_METHOD_TRANSCODE = 2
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
