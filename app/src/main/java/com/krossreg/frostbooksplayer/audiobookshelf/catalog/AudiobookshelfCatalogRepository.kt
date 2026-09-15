package com.krossreg.frostbooksplayer.audiobookshelf.catalog

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.audiobookshelf.api.*
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.*
import com.krossreg.frostbooksplayer.core.db.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AbsSyncSummary(
    val librariesSynced: Int,
    val itemsUpserted: Int,
    val failedLibraries: List<String>,
) {
    val complete: Boolean get() = failedLibraries.isEmpty()
}

interface AudiobookshelfCatalogRepository {
    fun libraries(profileId: String): Flow<List<AbsLibraryEntity>>
    suspend fun setLibraryEnabled(profileId: String, libraryId: String, enabled: Boolean)
    suspend fun sync(): AbsSyncSummary
    suspend fun refreshExpandedItem(profileId: String, itemId: String): AbsItemEntity
}

class DefaultAudiobookshelfCatalogRepository(
    private val context: Context,
    private val database: AudioDatabase,
    private val dao: AudiobookshelfDao,
    private val api: AudiobookshelfApi,
    private val connection: AudiobookshelfConnectionRepository,
    private val coverCache: AudiobookshelfCoverCache,
    private val gson: Gson,
) : AudiobookshelfCatalogRepository {
    /** A sync ID is destructive during final reconciliation, so only one may exist at a time. */
    private val syncMutex = Mutex()

    override fun libraries(profileId: String): Flow<List<AbsLibraryEntity>> = dao.observeLibraries(profileId)

    override suspend fun setLibraryEnabled(profileId: String, libraryId: String, enabled: Boolean) {
        database.withTransaction {
            dao.setLibraryEnabled(profileId, libraryId, enabled)
            database.getAudioBookDao().setRemoteLibraryExcluded(profileId, libraryId, !enabled)
            database.getEbookDao().setRemoteLibraryExcluded(profileId, libraryId, !enabled)
            if (!enabled) removeMirroredCollections(profileId, libraryId)
        }
    }

    override suspend fun sync(): AbsSyncSummary = syncMutex.withLock { syncUnlocked() }

    private suspend fun syncUnlocked(): AbsSyncSummary {
        val profile = connection.activeProfile() ?: throw IllegalStateException("Audiobookshelf is not connected")
        val remoteLibraries = connection.authorized { api.libraries(it) }.libraries
            ?: throw IOException("Audiobookshelf returned a malformed library response")
        val existing = dao.libraries(profile.id).associateBy(AbsLibraryEntity::libraryId)
        val libraryRows = remoteLibraries.map { library ->
            AbsLibraryEntity(
                profileId = profile.id,
                libraryId = library.id,
                name = library.name,
                mediaType = library.mediaType,
                enabled = existing[library.id]?.enabled ?: (library.mediaType == "book"),
                displayOrder = library.displayOrder,
                lastSuccessfulSyncAt = existing[library.id]?.lastSuccessfulSyncAt ?: 0L,
            )
        }
        dao.upsertLibraries(libraryRows)

        var itemCount = 0
        var libraryCount = 0
        val failures = mutableListOf<String>()
        for (library in libraryRows.filter { it.enabled && it.mediaType == "book" }) {
            val syncId = UUID.randomUUID().toString()
            val syncResult = runCatching {
                Log.i(TAG, "[${library.name}] Fetching series and collections before catalog items")
                val groupingState = fetchAndPublishGroupings(profile.id, library.libraryId)
                val seriesMemberships = mutableListOf<SeriesMembership>()
                // Unchanged items keep their stored series membership: the series endpoint
                // omits books on some server versions, so the fast path must not hollow
                // out groups that only expanded metadata ever populated.
                val storedSeriesMemberships = dao.groupingMembershipsOfType(profile.id, library.libraryId, "SERIES")
                    .map { membership ->
                        SeriesMembership(
                            itemId = membership.itemId,
                            libraryId = membership.libraryId,
                            seriesId = membership.groupingId,
                            seriesName = "",
                        )
                    }
                    .groupBy(SeriesMembership::itemId)
                var page = 0
                var seen = 0
                do {
                    val response = connection.authorized { api.libraryItems(it, library.libraryId, page, PAGE_SIZE) }
                    val results = response.results
                        ?: throw IOException("Audiobookshelf returned a malformed item page")
                    for (item in results) {
                        // Shelf/list responses are deliberately minified by Audiobookshelf and do
                        // not contain tracks, chapters, or ebook-file details. Persisting them as
                        // complete items produced a single invented "Full book" chapter.
                        val existing = dao.item(profile.id, item.id)
                        val detailIntact = existing != null &&
                            existing.updatedAt == item.updatedAt &&
                            (!existing.hasAudio || dao.hasTracks(profile.id, item.id))
                        if (detailIntact && existing != null) {
                            // The minified page already carries updatedAt and progress, so an
                            // item the server has not touched since the last successful sync
                            // skips its expanded-item round-trip entirely. A full crawl of a
                            // 2,000-item library drops from ~4,000 serial HTTP calls to ~20.
                            dao.markItemSeen(profile.id, item.id, syncId)
                            item.progress?.let { progress ->
                                upsertServerProgress(profile.id, item.id, progress, item.media?.duration ?: 0.0)
                            }
                            if (existing.audioBookId != null) {
                                refreshMissingCover(profile.id, item.id)
                            }
                            seriesMemberships += storedSeriesMemberships[item.id].orEmpty()
                            continue
                        }
                        val expanded = connection.authorized {
                            api.expandedItem(it, item.id, includeProgress = true)
                        }
                        val itemSeriesMemberships = expanded.media?.metadata?.series.orEmpty().map { series ->
                            SeriesMembership(
                                itemId = expanded.id,
                                libraryId = library.libraryId,
                                seriesId = series.id?.takeIf(String::isNotBlank),
                                seriesName = series.nameOrEmpty().trim(),
                            )
                        }
                        seriesMemberships += itemSeriesMemberships
                        // Publish each item immediately. The collection rows already exist, so
                        // their contents and covers fill progressively while later network calls
                        // are still running.
                        persistCatalogItemIncrementally(
                            profile.id,
                            library.libraryId,
                            syncId,
                            expanded,
                            null,
                            itemSeriesMemberships,
                            groupingState,
                        )
                        // Artwork lookup can involve disk/network work. It must not hold the book
                        // row—or its collection membership—hostage, so persist it as a follow-up.
                        coverCache.cover(profile.id, item.id)?.let { coverPath ->
                            persistCatalogCover(profile.id, item.id, coverPath)
                        }
                    }
                    itemCount += results.size
                    seen += results.size
                    Log.i(TAG, "[${library.name}] Published $seen/${response.total} catalog items")
                    page += 1
                } while (results.isNotEmpty() && seen < response.total)

                finalizeGroupings(profile.id, library.libraryId, groupingState, seriesMemberships)
                reconcileDeletion(profile.id, library.libraryId, syncId)
                libraryCount += 1
                Log.i(TAG, "[${library.name}] Catalog sync complete ($seen items)")
            }
            syncResult.exceptionOrNull()?.let { error ->
                if (error is CancellationException) throw error
                Log.e(TAG, "[${library.name}] Catalog sync failed", error)
                failures += library.name
            }
        }
        if (failures.isEmpty()) {
            val remoteIds = remoteLibraries.mapTo(HashSet(), AbsLibraryDto::id)
            existing.values.filter { it.libraryId !in remoteIds }.forEach { removed ->
                reconcileDeletion(profile.id, removed.libraryId, "removed:${UUID.randomUUID()}")
                database.withTransaction { removeMirroredCollections(profile.id, removed.libraryId) }
                dao.deleteLibrary(profile.id, removed.libraryId)
            }
            dao.updateLastSync(profile.id, System.currentTimeMillis())
        }
        return AbsSyncSummary(libraryCount, itemCount, failures)
    }

    override suspend fun refreshExpandedItem(profileId: String, itemId: String): AbsItemEntity {
        val existing = dao.item(profileId, itemId) ?: throw IllegalArgumentException("Unknown Audiobookshelf item")
        val expanded = connection.authorized { api.expandedItem(it, itemId, includeProgress = true) }
        val coverPath = coverCache.cover(profileId, itemId)
        database.withTransaction {
            val recoveredLocalAudio = upsertCatalogItem(
                profileId,
                existing.libraryId,
                expanded,
                existing.lastSeenSyncId,
                coverPath,
            )
            replaceTracksAndChapters(profileId, expanded, recoveredLocalAudio)
        }
        return dao.item(profileId, itemId) ?: existing
    }

    private suspend fun persistCatalogItemIncrementally(
        profileId: String,
        libraryId: String,
        syncId: String,
        expanded: AbsLibraryItemDto,
        coverPath: String?,
        seriesMemberships: List<SeriesMembership>,
        groupingState: GroupingSyncState,
    ) {
        database.withTransaction {
            val recoveredLocalAudio = upsertCatalogItem(profileId, libraryId, expanded, syncId, coverPath)
            publishIncrementalSeriesMemberships(profileId, libraryId, seriesMemberships, groupingState)
            groupingState.primaryAssignments[expanded.id]?.let { collectionId ->
                database.getAudioBookDao().setRemoteCollection(profileId, expanded.id, collectionId)
                database.getEbookDao().setRemoteCollection(profileId, expanded.id, collectionId)
            }
            replaceTracksAndChapters(profileId, expanded, recoveredLocalAudio)
        }
    }

    private suspend fun persistCatalogCover(profileId: String, itemId: String, coverPath: String) {
        database.withTransaction {
            val item = dao.item(profileId, itemId) ?: return@withTransaction
            item.audioBookId?.let { audioBookId ->
                database.getAudioBookDao().updateImage(audioBookId, ByteArray(0), coverPath)
            }
            item.ebookRowId?.let {
                database.getEbookDao().getEbookByRemoteItem(profileId, itemId)?.let { ebook ->
                    database.getEbookDao().updateEbook(ebook.copy(coverPath = coverPath))
                }
            }
        }
    }

    private suspend fun upsertCatalogItem(
        profileId: String,
        libraryId: String,
        remote: AbsLibraryItemDto,
        syncId: String,
        coverPath: String?,
    ): Map<Int, String> {
        val media = remote.media
        val metadata = media?.metadata
        val previous = dao.item(profileId, remote.id)
        val hasAudio = media != null && (media.duration > 0.0 || media.numTracks > 0 || media.numAudioFiles > 0 || !media.tracks.isNullOrEmpty() || !media.audioFiles.isNullOrEmpty())
        val ebook = media?.ebookFile
        val hasEbook = ebook != null && (
            ebook.mimeType.equals("application/epub+zip", true) ||
                ebook.metadata?.ext.equals("epub", true) ||
                ebook.metadata?.filename?.endsWith(".epub", true) == true
            )
        val author = metadata?.authorName?.takeIf(String::isNotBlank)
            ?: metadata?.authors?.joinToString(", ") { it.nameOrEmpty() }.orEmpty()
        val narrator = metadata?.narratorName?.takeIf(String::isNotBlank)
            ?: metadata?.narrators?.joinToString(", ").orEmpty()
        val title = metadata?.title?.takeIf(String::isNotBlank) ?: "Untitled"
        val audioBookId = if (hasAudio) previous?.audioBookId ?: stableId("audio:$profileId:${remote.id}") else null
        var ebookRowId = if (hasEbook) previous?.ebookRowId else null
        var recoveredLocalAudio = emptyMap<Int, String>()

        val progress = remote.progress
        if (hasAudio && audioBookId != null) {
            val old = database.getAudioBookDao().getAudioBookByRemoteItem(profileId, remote.id)
            // A previously overlapping reconciliation could have detached a downloaded ABS book
            // into a local book before deleting its track rows. Capture those physical SAF URIs
            // before restoring the logical chapter layout so the download remains playable.
            if (
                old?.book?.origin == MediaOrigin.LOCAL &&
                old.book.availability == MediaAvailability.ON_DEVICE
            ) {
                recoveredLocalAudio = old.bookFiles.mapNotNull { file ->
                    val index = file.index ?: return@mapNotNull null
                    file.path.takeIf { it.startsWith("content://") }?.let { index to it }
                }.toMap()
            }
            val resolvedCoverPath = coverPath ?: old?.book?.imageURL.orEmpty()
            val book = AudioBookEntity(
                id = old?.book?.id ?: 0,
                name = title,
                author = author,
                narrator = narrator,
                year = metadata?.publishedYear.orEmpty(),
                source = old?.book?.source.orEmpty(),
                genre = metadata?.genres?.joinToString(", ").orEmpty(),
                currentIndex = chapterIndex(media?.chapters.orEmpty(), progress?.currentTime ?: 0.0),
                image = old?.book?.image?.takeIf { resolvedCoverPath.isBlank() } ?: ByteArray(0),
                imageURL = resolvedCoverPath,
                audioBookId = audioBookId,
                collectionId = old?.book?.collectionId,
                addedOn = remote.addedAt.takeIf { it > 0L } ?: old?.book?.addedOn ?: System.currentTimeMillis(),
                isFinished = progress?.isFinished ?: old?.book?.isFinished ?: false,
                isExcluded = old?.book?.isExcluded ?: false,
                lastActivity = old?.book?.lastActivity ?: 0L,
                origin = MediaOrigin.AUDIOBOOKSHELF,
                remoteProfileId = profileId,
                remoteItemId = remote.id,
                remoteLibraryId = libraryId,
                availability = old?.book?.availability ?: MediaAvailability.REMOTE_ONLY,
                downloadState = old?.book?.downloadState ?: RemoteDownloadState.NONE,
            )
            val files = logicalChapterFiles(profileId, remote.id, audioBookId, media, progress?.currentTime ?: 0.0)
            if (old == null) database.getAudioBookDao().insertBookAndFiles(book, files)
            else database.getAudioBookDao().replaceBookMetadataAndFiles(book, files)
        }

        if (hasEbook) {
            val old = database.getEbookDao().getEbookByRemoteItem(profileId, remote.id)
            val row = EbookEntity(
                id = old?.id ?: 0,
                name = title,
                author = author,
                path = old?.path.orEmpty(),
                coverPath = coverPath ?: old?.coverPath.orEmpty(),
                collectionId = old?.collectionId,
                addedOn = remote.addedAt.takeIf { it > 0L } ?: old?.addedOn ?: System.currentTimeMillis(),
                progressPercent = progress?.ebookProgress?.toFloat()?.coerceIn(0f, 1f) ?: old?.progressPercent ?: 0f,
                lastReadPosition = old?.lastReadPosition ?: 0,
                lastReadChapter = old?.lastReadChapter ?: 0,
                isFinished = progress?.isFinished ?: old?.isFinished ?: false,
                isExcluded = old?.isExcluded ?: false,
                ebookId = old?.ebookId ?: stableId("ebook:$profileId:${remote.id}"),
                lastActivity = old?.lastActivity ?: 0L,
                origin = MediaOrigin.AUDIOBOOKSHELF,
                remoteProfileId = profileId,
                remoteItemId = remote.id,
                remoteLibraryId = libraryId,
                availability = old?.availability ?: MediaAvailability.REMOTE_ONLY,
                downloadState = old?.downloadState ?: RemoteDownloadState.NONE,
            )
            ebookRowId = if (old == null) database.getEbookDao().insertEbook(row).toInt() else {
                database.getEbookDao().updateEbook(row)
                old.id
            }
        }

        dao.upsertItem(
            AbsItemEntity(
                profileId = profileId,
                itemId = remote.id,
                libraryId = libraryId,
                title = title,
                subtitle = metadata?.subtitle.orEmpty(),
                authorName = author,
                narratorName = narrator,
                description = metadata?.description.orEmpty(),
                publishedYear = metadata?.publishedYear.orEmpty(),
                genresJson = gson.toJson(metadata?.genres.orEmpty()),
                isbn = metadata?.isbn?.trim()?.takeIf(String::isNotBlank),
                asin = metadata?.asin?.trim()?.takeIf(String::isNotBlank),
                durationSeconds = media?.duration ?: 0.0,
                addedAt = remote.addedAt,
                updatedAt = remote.updatedAt,
                hasAudio = hasAudio,
                hasEbook = hasEbook,
                ebookFileIno = ebook?.inoOrEmpty()?.takeIf(String::isNotBlank),
                ebookFilename = ebook?.metadata?.filename,
                ebookMimeType = ebook?.mimeType,
                ebookSize = ebook?.size,
                audioBookId = audioBookId,
                ebookRowId = ebookRowId,
                hiddenLocally = previous?.hiddenLocally ?: false,
                lastSeenSyncId = syncId,
            ),
        )
        dao.upsertItemLink(AbsItemLinkEntity(profileId, remote.id, audioBookId, ebookRowId))
        progress?.let { upsertServerProgress(profileId, remote.id, it, media?.duration ?: 0.0) }
        return recoveredLocalAudio
    }

    /**
     * Applies a server progress payload using the same single-clock arbitration as
     * playback: the server value wins only while no unsynced local edits are pending,
     * and serverLastUpdate records the local capture time rather than the server's
     * wall clock.
     */
    private suspend fun upsertServerProgress(
        profileId: String,
        itemId: String,
        progress: AbsProgressDto,
        mediaDuration: Double,
    ) {
        val existing = dao.progress(profileId, itemId)
        if (existing != null && existing.localDirtyAt > 0L) return
        val observedAt = System.currentTimeMillis()
        val rewinds = existing != null && progress.currentTime + 30 < existing.currentTimeSeconds
        dao.upsertProgress(
            AbsProgressEntity(
                profileId = profileId,
                itemId = itemId,
                currentTimeSeconds = progress.currentTime,
                durationSeconds = progress.duration.takeIf { it > 0.0 } ?: mediaDuration,
                ebookProgress = progress.ebookProgress,
                finished = progress.isFinished,
                serverLastUpdate = observedAt,
                localDirtyAt = 0L,
                undoCurrentTimeSeconds = if (rewinds) existing?.currentTimeSeconds else null,
                undoCapturedAt = if (rewinds) observedAt else null,
            ),
        )
    }

    /** Fills artwork for fast-path items that were skipped before their cover was cached. */
    private suspend fun refreshMissingCover(profileId: String, itemId: String) {
        val book = database.getAudioBookDao().getAudioBookByRemoteItem(profileId, itemId) ?: return
        if (book.book.imageURL.isNotBlank()) return
        coverCache.cover(profileId, itemId)?.let { coverPath ->
            persistCatalogCover(profileId, itemId, coverPath)
        }
    }

    private suspend fun replaceTracksAndChapters(
        profileId: String,
        remote: AbsLibraryItemDto,
        recoveredLocalAudio: Map<Int, String> = emptyMap(),
    ) {
        val item = dao.item(profileId, remote.id) ?: return
        val media = remote.media ?: return
        val previousTracks = dao.tracks(profileId, remote.id)
        dao.deleteTracks(profileId, remote.id)
        val filesByIndex = media.audioFiles.orEmpty().associateBy { it.index }
        dao.upsertTracks(media.tracks.orEmpty().map { track ->
            val file = filesByIndex[track.index]
            AbsAudioTrackEntity(
                profileId = profileId,
                itemId = remote.id,
                trackIndex = track.index,
                ino = file?.ino.orEmpty(),
                filename = file?.metadata?.filename ?: track.metadata?.filename ?: "Track ${track.index + 1}",
                mimeType = track.mimeType ?: file?.mimeType.orEmpty(),
                startOffsetSeconds = track.startOffset,
                durationSeconds = track.duration,
                size = file?.size ?: 0L,
                contentUrl = track.contentUrl,
                localDocumentUri = previousTracks.firstOrNull {
                    it.trackIndex == track.index || (file?.ino?.isNotBlank() == true && it.ino == file.ino)
                }?.localDocumentUri ?: recoveredLocalAudio[track.index],
            )
        })
        val audioBookId = item.audioBookId ?: return
        dao.deleteChapters(profileId, remote.id)
        val chapters = normalizedChapters(media)
        dao.upsertChapters(chapters.mapIndexed { index, chapter ->
            AbsChapterEntity(
                profileId = profileId,
                itemId = remote.id,
                chapterIndex = index,
                audioBookId = audioBookId,
                title = chapter.titleOrEmpty().ifBlank { "Chapter ${index + 1}" },
                startSeconds = chapter.start,
                endSeconds = chapter.end,
                logicalLocator = "abs://$profileId/${remote.id}/chapter/$index",
            )
        })
    }

    /**
     * Fetch and publish the lightweight grouping endpoints before starting any expensive item
     * expansion. Initial publication is deliberately non-destructive: some server versions omit
     * series members from this endpoint, so existing membership rows remain useful until expanded
     * metadata progressively refreshes them and the final atomic reconciliation runs.
     */
    private suspend fun fetchAndPublishGroupings(
        profileId: String,
        libraryId: String,
    ): GroupingSyncState {
        val remoteSeries = connection.authorized { api.librarySeries(it, libraryId) }.results
            ?: throw IOException("Audiobookshelf returned malformed series data")
        val collections = connection.authorized { api.libraryCollections(it, libraryId) }.results
            ?: throw IOException("Audiobookshelf returned malformed collection data")
        val mirrored = database.withTransaction {
            upsertGroupings(profileId, libraryId, "SERIES", remoteSeries)
            upsertGroupings(profileId, libraryId, "COLLECTION", collections)
            mirrorGroupingsAsCollections(
                profileId,
                libraryId,
                remoteSeries,
                collections,
                replaceAssignments = false,
            )
        }
        Log.i(
            TAG,
            "Published ${remoteSeries.size} series and ${collections.size} collections before item expansion",
        )
        return GroupingSyncState(
            remoteSeries = remoteSeries,
            collections = collections,
            collectionIds = mirrored.collectionIds.toMutableMap(),
            primaryAssignments = mirrored.primaryAssignments.toMutableMap(),
            seriesById = remoteSeries.associateBy(AbsGroupingDto::id).toMutableMap(),
            seriesIdByName = remoteSeries.associate { it.name.normalizedGroupingName() to it.id }.toMutableMap(),
        )
    }

    private suspend fun finalizeGroupings(
        profileId: String,
        libraryId: String,
        groupingState: GroupingSyncState,
        seriesMemberships: List<SeriesMembership>,
    ) {
        // Depending on the Audiobookshelf version and minification settings, the series endpoint
        // can omit its books array. Expanded metadata accumulated during the sync is authoritative
        // for those missing memberships.
        val series = mergeSeriesMembership(groupingState.remoteSeries, seriesMemberships)
        database.withTransaction {
            dao.deleteGroupingItemsOfType(profileId, "SERIES", libraryId)
            dao.deleteGroupingsOfType(profileId, "SERIES", libraryId)
            dao.deleteGroupingItemsOfType(profileId, "COLLECTION", libraryId)
            dao.deleteGroupingsOfType(profileId, "COLLECTION", libraryId)
            upsertGroupings(profileId, libraryId, "SERIES", series)
            upsertGroupings(profileId, libraryId, "COLLECTION", groupingState.collections)
            mirrorGroupingsAsCollections(
                profileId,
                libraryId,
                series,
                groupingState.collections,
                replaceAssignments = true,
            )
        }
    }

    /** Publish series discovered only in expanded metadata as soon as their item is committed. */
    private suspend fun publishIncrementalSeriesMemberships(
        profileId: String,
        libraryId: String,
        memberships: List<SeriesMembership>,
        state: GroupingSyncState,
    ) {
        if (memberships.isEmpty()) return
        check(connection.activeProfile()?.id == profileId) { "Audiobookshelf connection changed" }
        val collectionDao = database.getCollectionDao()
        val audiobookDao = database.getAudioBookDao()
        val ebookDao = database.getEbookDao()
        val prefix = mirroredCollectionPrefix(profileId, libraryId)

        memberships.distinctBy { it.itemId to (it.seriesId ?: it.seriesName.normalizedGroupingName()) }
            .forEach { membership ->
                val groupingId = membership.seriesId
                    ?.takeIf(String::isNotBlank)
                    ?: state.seriesIdByName[membership.seriesName.normalizedGroupingName()]
                    ?: return@forEach
                val group = state.seriesById[groupingId] ?: AbsGroupingDto(
                    id = groupingId,
                    libraryId = libraryId,
                    name = membership.seriesName,
                    books = emptyList(),
                ).also { created ->
                    state.seriesById[groupingId] = created
                    state.seriesIdByName[created.name.normalizedGroupingName()] = groupingId
                    dao.upsertGroupings(
                        listOf(
                            AbsGroupingEntity(
                                profileId,
                                "SERIES",
                                groupingId,
                                libraryId,
                                created.name,
                                created.description.orEmpty(),
                                created.updatedAt,
                            ),
                        ),
                    )
                }
                dao.upsertGroupingItems(
                    listOf(
                        AbsGroupingItemEntity(
                            profileId,
                            "SERIES",
                            groupingId,
                            libraryId,
                            membership.itemId,
                        ),
                    ),
                )

                val groupKey = "SERIES" to groupingId
                val path = mirroredCollectionPath(prefix, "SERIES", groupingId)
                val collectionId = state.collectionIds[groupKey]
                    ?: collectionDao.getCollectionByPath(path)?.id
                    ?: stableId("collection:$profileId:$libraryId:SERIES:$groupingId")
                state.collectionIds[groupKey] = collectionId
                val count = dao.groupingItemCount(profileId, "SERIES", groupingId)
                collectionDao.insert(
                    CollectionEntity(
                        id = collectionId,
                        name = group.name,
                        path = path,
                        bookCount = count,
                        coverArt = null,
                        isUserCreated = false,
                    ),
                )
                state.primaryAssignments.putIfAbsent(membership.itemId, collectionId)
                val primaryCollectionId = state.primaryAssignments.getValue(membership.itemId)
                audiobookDao.setRemoteCollection(profileId, membership.itemId, primaryCollectionId)
                ebookDao.setRemoteCollection(profileId, membership.itemId, primaryCollectionId)
            }
    }

    private fun mergeSeriesMembership(
        remoteSeries: List<AbsGroupingDto>,
        seriesMemberships: List<SeriesMembership>,
    ): List<AbsGroupingDto> {
        val merged = remoteSeries.toMutableList()
        seriesMemberships.forEach { membership ->
            val index = merged.indexOfFirst { group ->
                if (membership.seriesId != null) group.id == membership.seriesId
                else membership.seriesName.isNotEmpty() &&
                    group.name.trim().equals(membership.seriesName, ignoreCase = true)
            }
            val item = AbsLibraryItemDto(membership.itemId, membership.libraryId)
            if (index >= 0) {
                val group = merged[index]
                merged[index] = group.copy(
                    books = (group.books.orEmpty() + item).distinctBy(AbsLibraryItemDto::id),
                )
            } else if (membership.seriesId != null && membership.seriesName.isNotEmpty()) {
                merged += AbsGroupingDto(
                    id = membership.seriesId,
                    libraryId = membership.libraryId,
                    name = membership.seriesName,
                    books = listOf(item),
                )
            }
        }
        return merged
    }

    private suspend fun upsertGroupings(profileId: String, libraryId: String, type: String, groups: List<AbsGroupingDto>) {
        dao.upsertGroupings(groups.map { AbsGroupingEntity(profileId, type, it.id, libraryId, it.name, it.description.orEmpty(), it.updatedAt) })
        dao.upsertGroupingItems(groups.flatMap { group ->
            group.books.orEmpty().map { book -> AbsGroupingItemEntity(profileId, type, group.id, libraryId, book.id) }
        })
    }

    private suspend fun reconcileDeletion(profileId: String, libraryId: String, syncId: String) {        val stale = dao.itemIdsNotSeen(profileId, libraryId, syncId)
        database.withTransaction {
            stale.forEach { itemId ->
                database.getAudioBookDao().getAudioBookByRemoteItem(profileId, itemId)?.let { remote ->
                    if (remote.book.availability == MediaAvailability.ON_DEVICE) {
                        val tracks = dao.tracks(profileId, itemId)
                        val global = dao.progress(profileId, itemId)?.currentTimeSeconds ?: 0.0
                        remote.book.origin = MediaOrigin.LOCAL
                        remote.book.downloadState = RemoteDownloadState.NONE
                        remote.book.currentIndex = tracks.indexOfLast { global >= it.startOffsetSeconds }.coerceAtLeast(0)
                        val localFiles = tracks.mapNotNull { track ->
                            track.localDocumentUri?.let { uri ->
                                AudioBookFileEntity(
                                    audioBookId = remote.book.audioBookId,
                                    index = track.trackIndex,
                                    path = uri,
                                    name = track.filename,
                                    durationInSecs = track.durationSeconds.toFloat(),
                                    elapsedSeconds = (global - track.startOffsetSeconds)
                                        .coerceIn(0.0, track.durationSeconds).toFloat(),
                                    size = track.size,
                                )
                            }
                        }
                        if (localFiles.size == tracks.size && localFiles.isNotEmpty()) {
                            database.getAudioBookDao().replaceBookMetadataAndFiles(remote.book, localFiles)
                        } else {
                            // A partially-downloaded book cannot survive as a local book. Its
                            // SAF documents and download-part rows must go too, or a later sync
                            // of the same item resurrects the stale download as "complete".
                            deleteOrphanedDownloadDocuments(profileId, itemId)
                            database.getAudioBookDao().deleteBookAndFiles(remote.book)
                        }
                    } else database.getAudioBookDao().deleteBookAndFiles(remote.book)
                }
                database.getEbookDao().getEbookByRemoteItem(profileId, itemId)?.let { remote ->
                    if (remote.availability == MediaAvailability.ON_DEVICE) {
                        database.getEbookDao().updateEbook(remote.copy(origin = MediaOrigin.LOCAL, downloadState = RemoteDownloadState.NONE))
                    } else database.getEbookDao().deleteEbook(remote)
                }
                dao.deleteItemLink(profileId, itemId)
                dao.deleteTracks(profileId, itemId)
                dao.deleteChapters(profileId, itemId)
                dao.deleteItemProgress(profileId, itemId)
                dao.deleteItemBookmarks(profileId, itemId)
                dao.deleteItemGroupingMembership(profileId, itemId)
                dao.deleteDownloadParts(profileId, itemId)
            }
            dao.deleteItemsNotSeen(profileId, libraryId, syncId)
        }
    }

    /** Removes SAF documents and part rows for a download that is being discarded. */
    private suspend fun deleteOrphanedDownloadDocuments(profileId: String, itemId: String) {
        val parts = dao.downloadParts(profileId, itemId)
        if (parts.isEmpty()) return
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            parts.flatMap { listOfNotNull(it.partDocumentUri, it.completedDocumentUri) }
                .distinct()
                .forEach { uri ->
                    runCatching { DocumentFile.fromSingleUri(context, Uri.parse(uri))?.delete() }
                }
        }
        dao.deleteDownloadParts(profileId, itemId)
    }

    private fun logicalChapterFiles(
        profileId: String,
        itemId: String,
        audioBookId: Long,
        media: AbsMediaDto?,
        currentTime: Double,
    ): List<AudioBookFileEntity> {
        val chapters = normalizedChapters(media)
        return chapters.mapIndexed { index, chapter ->
            val duration = (chapter.end - chapter.start).coerceAtLeast(0.001)
            AudioBookFileEntity(
                audioBookId = audioBookId,
                index = index,
                path = "abs://$profileId/$itemId/chapter/$index",
                name = chapter.titleOrEmpty().ifBlank { "Chapter ${index + 1}" },
                durationInSecs = duration.toFloat(),
                elapsedSeconds = (currentTime - chapter.start).coerceIn(0.0, duration).toFloat(),
                startTimeMs = 0L,
                size = 0L,
            )
        }
    }

    private fun normalizedChapters(media: AbsMediaDto?): List<AbsChapterDto> {
        if (media == null) return emptyList()
        val declared = media.chapters.orEmpty()
            .filter { it.end > it.start }
            .sortedBy(AbsChapterDto::start)
        if (declared.isNotEmpty()) return declared

        val tracks = media.tracks.orEmpty()
            .filter { it.duration > 0.0 }
            .sortedWith(compareBy<AbsTrackDto> { it.startOffset }.thenBy { it.index })
        if (tracks.isNotEmpty()) {
            return tracks.mapIndexed { index, track ->
                AbsChapterDto(
                    id = index,
                    start = track.startOffset,
                    end = track.startOffset + track.duration,
                    title = track.title?.takeIf(String::isNotBlank)
                        ?: track.metadata?.filename?.takeIf(String::isNotBlank)
                        ?: "Track ${index + 1}",
                )
            }
        }

        var offset = 0.0
        val files = media.audioFiles.orEmpty().filter { it.duration > 0.0 }
        if (files.isNotEmpty()) {
            return files.sortedBy { it.index }.mapIndexed { index, file ->
                val start = offset
                offset += file.duration
                AbsChapterDto(
                    id = index,
                    start = start,
                    end = offset,
                    title = file.metadata?.filename?.takeIf(String::isNotBlank) ?: "Track ${index + 1}",
                )
            }
        }
        val duration = media.duration.coerceAtLeast(0.001)
        return listOf(AbsChapterDto(id = 0, start = 0.0, end = duration, title = "Full book"))
    }

    private suspend fun mirrorGroupingsAsCollections(
        profileId: String,
        libraryId: String,
        series: List<AbsGroupingDto>,
        collections: List<AbsGroupingDto>,
        replaceAssignments: Boolean,
    ): MirroredGroupingResult {
        check(connection.activeProfile()?.id == profileId) { "Audiobookshelf connection changed" }
        val collectionDao = database.getCollectionDao()
        val audiobookDao = database.getAudioBookDao()
        val ebookDao = database.getEbookDao()
        val groups = buildList {
            addAll(series.map { "SERIES" to it })
            addAll(collections.map { "COLLECTION" to it })
        }
        val prefix = mirroredCollectionPrefix(profileId, libraryId)
        val existingRows = collectionDao.getAllCollectionsSync()
            .filter { !it.isUserCreated && it.path.startsWith(prefix) }
        val existing = existingRows.groupBy(CollectionEntity::path)
            .mapValues { (_, rows) -> rows.minBy(CollectionEntity::id) }
        // Older imports could leave more than one row for a server group. Keep one
        // stable identity and move every book before removing the redundant rows.
        existingRows.filter { it.id != existing.getValue(it.path).id }.forEach { duplicate ->
            val retainedId = existing.getValue(duplicate.path).id
            collectionDao.moveCollectionContents(duplicate.id, retainedId)
            collectionDao.delete(duplicate)
        }
        val paths = groups.mapTo(HashSet()) { (type, group) -> mirroredCollectionPath(prefix, type, group.id) }

        if (replaceAssignments) {
            audiobookDao.clearRemoteCollectionAssignments(profileId, libraryId)
            ebookDao.clearRemoteCollectionAssignments(profileId, libraryId)
        }
        val stale = existing.values.filter { it.path !in paths }
        if (!replaceAssignments && stale.isNotEmpty()) {
            val staleIds = stale.map(CollectionEntity::id)
            audiobookDao.spillBooksFromCollections(staleIds)
            ebookDao.spillEbooksFromCollections(staleIds)
        }
        stale.forEach { collectionDao.delete(it) }

        val mirroredIds = HashMap<Pair<String, String>, Long>()
        groups.forEach { (type, group) ->
            val path = mirroredCollectionPath(prefix, type, group.id)
            val previous = existing[path]
            val id = previous?.id ?: stableId("collection:$profileId:$libraryId:$type:${group.id}")
            mirroredIds[type to group.id] = id
        }

        val assignments = LinkedHashMap<String, Long>()
        groups
            .sortedWith(
                compareBy<Pair<String, AbsGroupingDto>> { it.second.books.orEmpty().size }
                    .thenBy { if (it.first == "SERIES") 0 else 1 }
                    .thenBy { it.second.name },
            )
            .forEach { (type, group) ->
                val collectionId = mirroredIds.getValue(type to group.id)
                group.books.orEmpty().forEach { assignments.putIfAbsent(it.id, collectionId) }
            }
        groups.forEach { (type, group) ->
            val path = mirroredCollectionPath(prefix, type, group.id)
            val previous = existing[path]
            val id = mirroredIds.getValue(type to group.id)
            collectionDao.insert(
                CollectionEntity(
                    id = id,
                    name = group.name,
                    path = path,
                    // Display the authoritative server membership count. The legacy
                    // collectionId assignment below can represent only one group per
                    // item and must not make overlapping server groups appear empty.
                    bookCount = group.books?.map { it.id }?.distinct()?.size
                        ?: previous?.bookCount
                        ?: 0,
                    coverArt = null,
                    isUserCreated = false,
                ),
            )
        }

        // The core library model has one primary collection per item. Prefer the most
        // specific (smallest) server group while retaining every server grouping in the
        // many-to-many ABS tables for browsing and future overlap-aware UI.
        assignments.forEach { (itemId, collectionId) ->
            audiobookDao.setRemoteCollection(profileId, itemId, collectionId)
            ebookDao.setRemoteCollection(profileId, itemId, collectionId)
        }
        return MirroredGroupingResult(mirroredIds, assignments)
    }

    private suspend fun removeMirroredCollections(profileId: String, libraryId: String) {
        val collectionDao = database.getCollectionDao()
        val prefix = mirroredCollectionPrefix(profileId, libraryId)
        val mirrored = collectionDao.getAllCollectionsSync().filter { it.path.startsWith(prefix) }
        if (mirrored.isEmpty()) return
        database.getAudioBookDao().clearRemoteCollectionAssignments(profileId, libraryId)
        database.getEbookDao().clearRemoteCollectionAssignments(profileId, libraryId)
        for (collection in mirrored) collectionDao.delete(collection)
    }

    private fun mirroredCollectionPrefix(profileId: String, libraryId: String) =
        "audiobookshelf-group://$profileId/$libraryId/"

    private fun mirroredCollectionPath(prefix: String, type: String, groupingId: String) =
        "$prefix${type.lowercase()}/$groupingId"

    private fun chapterIndex(chapters: List<AbsChapterDto>, globalSeconds: Double): Int =
        chapters.indexOfLast { globalSeconds >= it.start }.coerceAtLeast(0)

    private fun stableId(value: String): Long {
        val raw = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(value.toByteArray())).long
        return when {
            raw == 0L -> -1L
            raw > 0L -> -raw
            else -> raw
        }
    }

    companion object {
        private const val TAG = "AudiobookshelfSync"
        private const val PAGE_SIZE = 100
    }

    private data class MirroredGroupingResult(
        val collectionIds: Map<Pair<String, String>, Long>,
        val primaryAssignments: Map<String, Long>,
    )

    private data class GroupingSyncState(
        val remoteSeries: List<AbsGroupingDto>,
        val collections: List<AbsGroupingDto>,
        val collectionIds: MutableMap<Pair<String, String>, Long>,
        val primaryAssignments: MutableMap<String, Long>,
        val seriesById: MutableMap<String, AbsGroupingDto>,
        val seriesIdByName: MutableMap<String, String>,
    )

    private data class SeriesMembership(
        val itemId: String,
        val libraryId: String,
        val seriesId: String?,
        val seriesName: String,
    )
}

private fun String.normalizedGroupingName(): String = trim().lowercase()
