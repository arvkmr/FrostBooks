package com.krossreg.frostbooksplayer.core.objects

import com.google.gson.annotations.SerializedName
import com.krossreg.frostbooksplayer.core.CoverRef
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.ui.HomeItem
import com.krossreg.frostbooksplayer.ui.viewmodels.HomeSections
import java.util.LinkedList

/**
 * Lightweight, Gson-serializable snapshot of [HomeSections] plus auxiliary data
 * needed by the home screen (collection cover grids, currently-playing item).
 * Contains no BLOBs (ByteArray) and no file-object lists (LinkedList<AudioFile>).
 *
 * Every field carries an explicit @SerializedName because this is an on-disk format read
 * back by a *later* build of the app. Left unannotated, R8 renames the properties, the
 * cache is written under one set of obfuscated keys and read under another, and the home
 * screen loses its cache on every update -- or, if a rename collides with another field of
 * the same type, restores the wrong section. HomeSectionsCacheWireNameTest pins the names.
 */
data class HomeSectionsCache(
    @SerializedName("recentlyAdded") val recentlyAdded: List<SectionItemCache>,
    @SerializedName("started") val started: List<SectionItemCache>,
    @SerializedName("collections") val collections: List<CollectionCache>,
    @SerializedName("authors") val authors: List<AuthorCache>,
    @SerializedName("finished") val finished: List<SectionItemCache>,
    @SerializedName("mostRecent") val mostRecent: SectionItemCache?,
    /** collectionId → cover file paths for collection tile grids. */
    @SerializedName("collectionCovers") val collectionCovers: Map<Long, List<String>> = emptyMap(),
    @SerializedName("schemaVersion") val schemaVersion: Int = 1
)

data class SectionItemCache(
    @SerializedName("displayId") val displayId: String,
    @SerializedName("name") val name: String,
    @SerializedName("author") val author: String,
    @SerializedName("narrator") val narrator: String,
    @SerializedName("addedOn") val addedOn: Long,
    @SerializedName("lastActivity") val lastActivity: Long,
    @SerializedName("isFinished") val isFinished: Boolean,
    @SerializedName("audioBookId") val audioBookId: Long = -1L,
    @SerializedName("ebookId") val ebookId: Int = -1,
    @SerializedName("coverPath") val coverPath: String,
    @SerializedName("progressPercent") val progressPercent: Int = 0
)

data class CollectionCache(
    @SerializedName("id") val id: Long,
    @SerializedName("name") val name: String,
    @SerializedName("bookCount") val bookCount: Int,
    @SerializedName("path") val path: String,
    @SerializedName("parentCollectionId") val parentCollectionId: Long? = null,
    @SerializedName("gridCoverPaths") val gridCoverPaths: List<String> = emptyList()
)

data class AuthorCache(
    @SerializedName("name") val name: String,
    @SerializedName("bookCount") val bookCount: Int,
    @SerializedName("path") val path: String,
    @SerializedName("gridCoverPaths") val gridCoverPaths: List<String> = emptyList()
)

// ── HomeSections ↔ HomeSectionsCache ──────────────────────────────────────

fun HomeSections.toCache(
    collectionCovers: Map<Long, List<CoverRef>>
): HomeSectionsCache = HomeSectionsCache(
    recentlyAdded = recentlyAdded.map { it.toSectionItemCache() },
    started = started.map { it.toSectionItemCache() },
    collections = collections.map { it.toCollectionCache() },
    authors = authors.map { it.toAuthorCache() },
    finished = finished.map { it.toSectionItemCache() },
    mostRecent = mostRecent?.toSectionItemCache(),
    collectionCovers = collectionCovers.mapValues { (_, refs) ->
        refs.mapNotNull { (it as? CoverRef.Path)?.path }
    }
)

data class CachedHomeState(
    val sections: HomeSections,
    val collectionCovers: Map<Long, List<CoverRef>>
)

fun HomeSectionsCache.toHomeState(): CachedHomeState {
    fun buildItems(cached: List<SectionItemCache>): List<HomeItem> =
        cached.map { it.toHomeItem() }

    return CachedHomeState(
        sections = HomeSections(
            recentlyAdded = buildItems(recentlyAdded).take(20),
            started = buildItems(started),
            collections = collections.map { it.toCollectionEntity() },
            authors = authors.map { it.toCollectionEntity() },
            finished = buildItems(finished),
            mostRecent = mostRecent?.toHomeItem()
        ),
        collectionCovers = collectionCovers.mapValues { (_, paths) ->
            paths.map { CoverRef.Path(it) }
        }
    )
}

// ── HomeItem ↔ SectionItemCache ───────────────────────────────────────────

private fun HomeItem.toSectionItemCache(): SectionItemCache = when (this) {
    is HomeItem.AudioBookItem -> SectionItemCache(
        displayId = id,
        name = book.name,
        author = book.author,
        narrator = book.narrator,
        addedOn = book.addedOn,
        lastActivity = book.lastActivity,
        isFinished = book.isFinished,
        audioBookId = book.audioBookId,
        coverPath = book.albumArtURL,
        progressPercent = computeProgressPercent(book.audioFileList)
    )
    is HomeItem.EbookItem -> SectionItemCache(
        displayId = id,
        name = ebook.name,
        author = ebook.author,
        narrator = "",
        addedOn = ebook.addedOn,
        lastActivity = ebook.lastActivity,
        isFinished = ebook.isFinished,
        ebookId = ebook.id,
        coverPath = ebook.coverPath,
        progressPercent = (ebook.progressPercent * 100).toInt()
    )
    is HomeItem.CollectionItem -> SectionItemCache(
        displayId = id,
        name = collection.name,
        author = "",
        narrator = "",
        addedOn = lastAddedOn,
        lastActivity = 0L,
        isFinished = false,
        coverPath = ""
    )
}

private fun SectionItemCache.toHomeItem(): HomeItem =
    if (audioBookId != -1L) {
        HomeItem.AudioBookItem(
            AudioBook(
                audioBookId = audioBookId,
                name = name,
                author = author,
                narrator = narrator,
                albumArtURL = coverPath,
                addedOn = addedOn,
                lastActivity = lastActivity,
                isFinished = isFinished,
                albumArt = null,
                audioFileList = LinkedList()
            )
        )
    } else {
        HomeItem.EbookItem(
            EbookEntity(
                id = ebookId,
                ebookId = ebookId.toLong(),
                name = name,
                author = author,
                path = "",
                coverPath = coverPath,
                addedOn = addedOn,
                lastActivity = lastActivity,
                isFinished = isFinished,
                progressPercent = progressPercent / 100f
            )
        )
    }

// ── CollectionEntity → CollectionCache ────────────────────────────────────

private fun CollectionEntity.toCollectionCache(): CollectionCache = CollectionCache(
    id = id,
    name = name,
    bookCount = bookCount,
    path = path,
    parentCollectionId = parentCollectionId,
    gridCoverPaths = gridCovers.mapNotNull { (it as? CoverRef.Path)?.path }
)

private fun CollectionCache.toCollectionEntity(): CollectionEntity =
    CollectionEntity(
        id = id,
        name = name,
        path = path,
        bookCount = bookCount,
        parentCollectionId = parentCollectionId,
        coverArt = null
    ).apply {
        gridCovers = gridCoverPaths.map { CoverRef.Path(it) }
    }

// ── Author (CollectionEntity) → AuthorCache ───────────────────────────────

private fun CollectionEntity.toAuthorCache(): AuthorCache = AuthorCache(
    name = name,
    bookCount = bookCount,
    path = path,
    gridCoverPaths = gridCovers.mapNotNull { (it as? CoverRef.Path)?.path }
)

private fun AuthorCache.toCollectionEntity(): CollectionEntity =
    CollectionEntity(
        name = name,
        path = path,
        bookCount = bookCount,
        coverArt = null
    ).apply {
        gridCovers = gridCoverPaths.map { CoverRef.Path(it) }
    }

// ── Helpers ────────────────────────────────────────────────────────────────

private fun computeProgressPercent(files: LinkedList<AudioFile>): Int {
    val totalDur = files.sumOf { it.durationinSecs.toDouble() }
    val totalElapsed = files.sumOf { it.elapsedSeconds.toDouble() }
    if (totalDur <= 0) return 0
    return ((totalElapsed / totalDur) * 100).toInt().coerceIn(0, 100)
}
