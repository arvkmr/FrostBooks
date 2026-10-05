package com.krossreg.frostbooksplayer.audiobookshelf.progress

import android.util.Log
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.audiobookshelf.api.*
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsPendingMutationEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsProgressEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.BookmarkEntity
import com.krossreg.frostbooksplayer.core.db.BookmarkDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsBookmarkEntity
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfActiveSessionRegistry
import kotlin.math.abs
import kotlin.math.roundToLong

class AudiobookshelfProgressSynchronizer(
    private val audiobookDao: AudiobookDao,
    private val bookmarkDao: BookmarkDao,
    private val dao: AudiobookshelfDao,
    private val connection: AudiobookshelfConnectionRepository,
    private val api: AudiobookshelfApi,
    private val gson: Gson,
    private val activeSessionRegistry: AudiobookshelfActiveSessionRegistry,
) {
    suspend fun reconcileServerBookmarks(profileId: String) {
        val remote = connection.authorized { api.authorize(it) }.user?.bookmarks ?: return
        val seen = mutableSetOf<String>()
        for (serverBookmark in remote) {
            val itemId = serverBookmark.libraryItemIdOrEmpty().takeIf(String::isNotBlank) ?: continue
            val item = dao.item(profileId, itemId) ?: continue
            val audioBookId = item.audioBookId ?: continue
            val chapters = dao.chapters(profileId, itemId)
            val chapter = chapters.lastOrNull { serverBookmark.time >= it.startSeconds }
                ?: chapters.firstOrNull()
                ?: continue
            val chapterRelative = (serverBookmark.time - chapter.startSeconds)
                .coerceIn(0.0, chapter.endSeconds - chapter.startSeconds)
            val localBookmarks = bookmarkDao.getBookmarksForBookSync(audioBookId)
            val local = localBookmarks.firstOrNull { bookmark ->
                val localStart = chapters.getOrNull(bookmark.chapterIndex)?.startSeconds ?: 0.0
                abs(localStart + bookmark.timestamp - serverBookmark.time) <= 1.0
            }
            val localId = if (local == null) {
                bookmarkDao.insert(
                    BookmarkEntity(
                        audioBookId = audioBookId,
                        audioFileId = chapter.logicalLocator,
                        timestamp = chapterRelative.toFloat(),
                        note = serverBookmark.titleOrEmpty(),
                        chapterIndex = chapter.chapterIndex,
                        createdAt = serverBookmark.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    ),
                )
            } else {
                if (local.note != serverBookmark.titleOrEmpty() || abs(local.timestamp - chapterRelative) > 0.01) {
                    bookmarkDao.update(
                        local.copy(
                            audioFileId = chapter.logicalLocator,
                            timestamp = chapterRelative.toFloat(),
                            note = serverBookmark.titleOrEmpty(),
                            chapterIndex = chapter.chapterIndex,
                        ),
                    )
                }
                local.id
            }
            val key = "$itemId:${serverBookmark.time.roundToLong()}"
            seen += key
            dao.upsertBookmark(
                AbsBookmarkEntity(
                    profileId = profileId,
                    itemId = itemId,
                    bookmarkKey = key,
                    remoteTimeSeconds = serverBookmark.time,
                    timeSeconds = serverBookmark.time,
                    title = serverBookmark.titleOrEmpty(),
                    localBookmarkId = localId,
                    serverLastUpdate = System.currentTimeMillis(),
                ),
            )
        }
        dao.bookmarks(profileId).filter { "${it.itemId}:${it.remoteTimeSeconds.roundToLong()}" !in seen }
            .forEach { removed ->
                removed.localBookmarkId?.let { bookmarkDao.deleteBookmarkById(it) }
                dao.deleteBookmark(profileId, removed.itemId, removed.bookmarkKey)
            }
    }

    suspend fun recoverUnfinishedSessions(profileId: String) {
        for (session in dao.unfinishedSessions(profileId)) {
            if (activeSessionRegistry.isActive(session.sessionId)) continue
            val success = runCatching {
                connection.authorized { config ->
                    api.syncSession(
                        config,
                        session.sessionId,
                        AbsSessionSyncDto(
                            currentTime = session.currentTimeSeconds,
                            timeListened = session.timeListenedSeconds,
                            duration = session.durationSeconds,
                        ),
                    )
                    api.closeSession(config, session.sessionId)
                }
            }.isSuccess
            if (success) dao.deleteSession(session.sessionId)
        }
    }

    suspend fun drainPending(): Boolean {
        // Playback can produce checkpoints much faster than a disconnected server can accept
        // them. Only the newest position for an item is authoritative; replaying the backlog
        // would move the server through stale positions and can leave it behind again.
        dao.deleteSupersededPlaybackProgress()
        val pending = dao.pendingMutations(System.currentTimeMillis())
        var allSucceeded = true
        for (mutation in pending) {
            val result = runCatching {
                val json = gson.fromJson(mutation.payloadJson, com.google.gson.JsonObject::class.java)
                connection.authorized { config ->
                    when (mutation.mutationType) {
                        "SESSION_SYNC", "SESSION_SYNC_CLOSE" -> {
                            val sessionId = json["sessionId"].asString
                            api.syncSession(
                                config,
                                sessionId,
                                AbsSessionSyncDto(
                                    json["currentTime"].asDouble,
                                    json["timeListened"].asLong,
                                    json["duration"].asDouble,
                                ),
                            )
                            if (mutation.mutationType == "SESSION_SYNC_CLOSE") api.closeSession(config, sessionId)
                        }
                        "LOCAL_SESSION_SYNC" -> api.syncLocalSession(
                            config,
                            gson.fromJson(json, AbsLocalSessionDto::class.java),
                        )
                        "BOOKMARK_CREATE" -> api.createBookmark(config, mutation.itemId, gson.fromJson(json, AbsBookmarkMutationDto::class.java))
                        "BOOKMARK_UPDATE" -> api.updateBookmark(config, mutation.itemId, gson.fromJson(json, AbsBookmarkMutationDto::class.java))
                        "BOOKMARK_DELETE" -> api.deleteBookmark(config, mutation.itemId, json["time"].asDouble)
                        else -> api.updateProgress(
                            config,
                            mutation.itemId,
                            AbsProgressUpdateDto(
                                currentTime = json.get("currentTime")?.asDouble,
                                duration = json.get("duration")?.asDouble,
                                ebookProgress = json.get("ebookProgress")?.asDouble,
                                isFinished = json.get("isFinished")?.asBoolean,
                            ),
                        )
                    }
                }
            }
            if (result.isSuccess) {
                dao.deleteMutation(mutation.id)
            } else {
                allSucceeded = false
                Log.w(
                    TAG,
                    "Pending ${mutation.mutationType} failed for item ${mutation.itemId}",
                    result.exceptionOrNull(),
                )
                dao.updateMutation(
                    mutation.copy(
                        attemptCount = mutation.attemptCount + 1,
                        nextAttemptAt = System.currentTimeMillis() + retryDelay(mutation.attemptCount + 1),
                    ),
                )
            }
        }
        return allSucceeded
    }

    private fun retryDelay(attempt: Int): Long =
        (30_000L * (1L shl attempt.coerceIn(0, 8))).coerceAtMost(6L * 60L * 60L * 1000L)

    suspend fun audiobookFinished(audioBookId: Long, finished: Boolean) {
        val book = audiobookDao.getAudioBookSync(audioBookId)?.book ?: return
        val profileId = book.remoteProfileId ?: return
        val itemId = book.remoteItemId ?: return
        val now = System.currentTimeMillis()
        val existing = dao.progress(profileId, itemId)
        dao.upsertProgress(
            existing?.copy(finished = finished, localDirtyAt = now)
                ?: AbsProgressEntity(profileId, itemId, finished = finished, localDirtyAt = now),
        )
        mutate(profileId, itemId, "PROGRESS_UPDATE", AbsProgressUpdateDto(isFinished = finished)) {
            api.updateProgress(it, itemId, AbsProgressUpdateDto(isFinished = finished))
        }
    }

    suspend fun clearAudiobook(audioBookId: Long) {
        val book = audiobookDao.getAudioBookSync(audioBookId)?.book ?: return
        val profileId = book.remoteProfileId ?: return
        val itemId = book.remoteItemId ?: return
        val update = AbsProgressUpdateDto(currentTime = 0.0, isFinished = false)
        val existing = dao.progress(profileId, itemId)
        dao.upsertProgress(
            existing?.copy(
                currentTimeSeconds = 0.0,
                finished = false,
                localDirtyAt = System.currentTimeMillis(),
                undoCurrentTimeSeconds = null,
                undoCapturedAt = null,
            ) ?: AbsProgressEntity(profileId, itemId, localDirtyAt = System.currentTimeMillis()),
        )
        mutate(profileId, itemId, "PROGRESS_RESET", update) { api.updateProgress(it, itemId, update) }
    }

    suspend fun restoreRewindCheckpoint(audioBookId: Long): Boolean {
        val joined = audiobookDao.getAudioBookSync(audioBookId) ?: return false
        val profileId = joined.book.remoteProfileId ?: return false
        val itemId = joined.book.remoteItemId ?: return false
        val progress = dao.progress(profileId, itemId) ?: return false
        val restored = progress.undoCurrentTimeSeconds ?: return false
        val chapters = dao.chapters(profileId, itemId)
        if (chapters.isEmpty()) return false
        val selected = chapters.lastOrNull { restored >= it.startSeconds } ?: chapters.first()
        joined.book.currentIndex = selected.chapterIndex
        audiobookDao.update(joined.book)
        audiobookDao.updateFilesForBook(
            joined.bookFiles.map { file ->
                val chapter = chapters.getOrNull(file.index ?: 0)
                if (chapter == null) file else file.copy(
                    elapsedSeconds = (restored - chapter.startSeconds)
                        .coerceIn(0.0, chapter.endSeconds - chapter.startSeconds)
                        .toFloat(),
                )
            },
        )
        val now = System.currentTimeMillis()
        dao.upsertProgress(
            progress.copy(
                currentTimeSeconds = restored,
                localDirtyAt = now,
                undoCurrentTimeSeconds = null,
                undoCapturedAt = null,
            ),
        )
        val update = AbsProgressUpdateDto(
            currentTime = restored,
            duration = progress.durationSeconds.takeIf { it > 0.0 },
            isFinished = false,
        )
        mutate(profileId, itemId, "PROGRESS_UPDATE", update) {
            api.updateProgress(it, itemId, update)
        }
        return true
    }

    suspend fun ebookProgress(ebook: EbookEntity, explicitReset: Boolean = false) {
        val profileId = ebook.remoteProfileId ?: return
        val itemId = ebook.remoteItemId ?: return
        val now = System.currentTimeMillis()
        val existing = dao.progress(profileId, itemId)
        dao.upsertProgress(
            existing?.copy(
                ebookProgress = ebook.progressPercent.toDouble(),
                finished = ebook.isFinished,
                localDirtyAt = now,
            ) ?: AbsProgressEntity(
                profileId = profileId,
                itemId = itemId,
                ebookProgress = ebook.progressPercent.toDouble(),
                finished = ebook.isFinished,
                localDirtyAt = now,
            ),
        )
        val update = AbsProgressUpdateDto(
            ebookProgress = ebook.progressPercent.toDouble(),
            isFinished = ebook.isFinished,
        )
        mutate(profileId, itemId, if (explicitReset) "EBOOK_PROGRESS_RESET" else "EBOOK_PROGRESS", update) {
            api.updateProgress(it, itemId, update)
        }
    }

    suspend fun bookmarkCreated(bookmark: BookmarkEntity) {
        val target = remoteBookmark(bookmark) ?: return
        val payload = AbsBookmarkMutationDto(bookmark.note.ifBlank { "Bookmark" }, target.globalSeconds)
        mutate(target.profileId, target.itemId, "BOOKMARK_CREATE", payload) { api.createBookmark(it, target.itemId, payload) }
    }

    suspend fun bookmarkUpdated(bookmark: BookmarkEntity) {
        val target = remoteBookmark(bookmark) ?: return
        val payload = AbsBookmarkMutationDto(bookmark.note.ifBlank { "Bookmark" }, target.globalSeconds)
        mutate(target.profileId, target.itemId, "BOOKMARK_UPDATE", payload) { api.updateBookmark(it, target.itemId, payload) }
    }

    suspend fun bookmarkDeleted(bookmark: BookmarkEntity) {
        val target = remoteBookmark(bookmark) ?: return
        mutate(target.profileId, target.itemId, "BOOKMARK_DELETE", mapOf("time" to target.globalSeconds)) {
            api.deleteBookmark(it, target.itemId, target.globalSeconds)
        }
    }

    private suspend fun remoteBookmark(bookmark: BookmarkEntity): RemoteBookmark? {
        val book = audiobookDao.getAudioBookSync(bookmark.audioBookId) ?: return null
        val profileId = book.book.remoteProfileId ?: return null
        val itemId = book.book.remoteItemId ?: return null
        val chapters = dao.chapters(profileId, itemId)
        val chapter = chapters.firstOrNull { it.chapterIndex == bookmark.chapterIndex } ?: return null
        val relative = bookmark.timestamp.toDouble()
            .coerceIn(0.0, chapter.endSeconds - chapter.startSeconds)
        return RemoteBookmark(profileId, itemId, chapter.startSeconds + relative)
    }

    private suspend fun mutate(
        profileId: String,
        itemId: String,
        type: String,
        payload: Any,
        request: suspend (AbsServerConfig) -> Unit,
    ) {
        if (runCatching { connection.authorized(request) }.isFailure) {
            dao.enqueueMutation(
                AbsPendingMutationEntity(
                    profileId = profileId,
                    itemId = itemId,
                    mutationType = type,
                    payloadJson = gson.toJson(payload),
                ),
            )
        }
    }

    private data class RemoteBookmark(val profileId: String, val itemId: String, val globalSeconds: Double)

    private companion object {
        const val TAG = "AudiobookshelfProgress"
    }
}
