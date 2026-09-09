package com.krossreg.frostbooksplayer.audiobookshelf.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "abs_profiles", indices = [Index(value = ["active"], unique = true)])
data class AbsProfileEntity(
    @PrimaryKey val id: String,
    val baseUrl: String,
    val displayName: String,
    val serverVersion: String,
    val authMode: String,
    val active: Boolean = true,
    val allowCleartext: Boolean = false,
    val customHeaderNamesJson: String = "[]",
    val createdAt: Long = System.currentTimeMillis(),
    val lastSuccessfulSyncAt: Long = 0L,
)

@Entity(
    tableName = "abs_libraries",
    primaryKeys = ["profileId", "libraryId"],
    indices = [Index("profileId"), Index("enabled")],
)
data class AbsLibraryEntity(
    val profileId: String,
    val libraryId: String,
    val name: String,
    val mediaType: String,
    val enabled: Boolean = true,
    val displayOrder: Int = 0,
    val lastSuccessfulSyncAt: Long = 0L,
)

@Entity(
    tableName = "abs_items",
    primaryKeys = ["profileId", "itemId"],
    indices = [Index("libraryId"), Index("lastSeenSyncId"), Index("audioBookId"), Index("ebookRowId")],
)
data class AbsItemEntity(
    val profileId: String,
    val itemId: String,
    val libraryId: String,
    val title: String,
    val subtitle: String = "",
    val authorName: String = "",
    val narratorName: String = "",
    val description: String = "",
    val publishedYear: String = "",
    val genresJson: String = "[]",
    val isbn: String? = null,
    val asin: String? = null,
    val durationSeconds: Double = 0.0,
    val addedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val hasAudio: Boolean = false,
    val hasEbook: Boolean = false,
    val ebookFileIno: String? = null,
    val ebookFilename: String? = null,
    val ebookMimeType: String? = null,
    val ebookSize: Long? = null,
    val audioBookId: Long? = null,
    val ebookRowId: Int? = null,
    val hiddenLocally: Boolean = false,
    val lastSeenSyncId: String,
)

@Entity(
    tableName = "abs_item_links",
    primaryKeys = ["profileId", "itemId"],
    indices = [Index("audioBookId"), Index("ebookRowId")],
)
data class AbsItemLinkEntity(
    val profileId: String,
    val itemId: String,
    val audioBookId: Long? = null,
    val ebookRowId: Int? = null,
)

@Entity(
    tableName = "abs_audio_tracks",
    primaryKeys = ["profileId", "itemId", "trackIndex"],
    indices = [Index(value = ["profileId", "itemId"])],
)
data class AbsAudioTrackEntity(
    val profileId: String,
    val itemId: String,
    val trackIndex: Int,
    val ino: String,
    val filename: String,
    val mimeType: String,
    val startOffsetSeconds: Double,
    val durationSeconds: Double,
    val size: Long,
    val contentUrl: String? = null,
    val localDocumentUri: String? = null,
)

@Entity(
    tableName = "abs_chapters",
    primaryKeys = ["profileId", "itemId", "chapterIndex"],
    indices = [Index(value = ["profileId", "itemId"]), Index("audioBookId")],
)
data class AbsChapterEntity(
    val profileId: String,
    val itemId: String,
    val chapterIndex: Int,
    val audioBookId: Long,
    val title: String,
    val startSeconds: Double,
    val endSeconds: Double,
    val logicalLocator: String,
)

@Entity(
    tableName = "abs_groupings",
    primaryKeys = ["profileId", "groupingType", "groupingId"],
    indices = [Index("name")],
)
data class AbsGroupingEntity(
    val profileId: String,
    val groupingType: String,
    val groupingId: String,
    val libraryId: String,
    val name: String,
    val description: String = "",
    val updatedAt: Long = 0L,
)

@Entity(
    tableName = "abs_grouping_items",
    primaryKeys = ["profileId", "groupingType", "groupingId", "itemId"],
    indices = [Index(value = ["profileId", "itemId"])],
)
data class AbsGroupingItemEntity(
    val profileId: String,
    val groupingType: String,
    val groupingId: String,
    val libraryId: String,
    val itemId: String,
    val sequence: String? = null,
)

@Entity(tableName = "abs_progress", primaryKeys = ["profileId", "itemId"])
data class AbsProgressEntity(
    val profileId: String,
    val itemId: String,
    val currentTimeSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val ebookProgress: Double? = null,
    val finished: Boolean = false,
    val serverLastUpdate: Long = 0L,
    val localDirtyAt: Long = 0L,
    val undoCurrentTimeSeconds: Double? = null,
    val undoCapturedAt: Long? = null,
)

@Entity(
    tableName = "abs_bookmarks",
    primaryKeys = ["profileId", "itemId", "bookmarkKey"],
    indices = [Index(value = ["profileId", "itemId", "timeSeconds"])],
)
data class AbsBookmarkEntity(
    val profileId: String,
    val itemId: String,
    val bookmarkKey: String,
    val remoteTimeSeconds: Double,
    val timeSeconds: Double,
    val title: String,
    val localBookmarkId: Long? = null,
    val serverLastUpdate: Long = 0L,
)

@Entity(
    tableName = "abs_pending_mutations",
    indices = [Index(value = ["profileId", "itemId"]), Index("nextAttemptAt")],
)
data class AbsPendingMutationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val profileId: String,
    val itemId: String,
    val mutationType: String,
    val payloadJson: String,
    val createdAt: Long = System.currentTimeMillis(),
    val attemptCount: Int = 0,
    val nextAttemptAt: Long = 0L,
)

@Entity(tableName = "abs_playback_sessions", indices = [Index("profileId"), Index("itemId")])
data class AbsPlaybackSessionEntity(
    @PrimaryKey val sessionId: String,
    val profileId: String,
    val itemId: String,
    val currentTimeSeconds: Double,
    val timeListenedSeconds: Long,
    val durationSeconds: Double,
    val playMethod: String,
    val updatedAt: Long = System.currentTimeMillis(),
    val closeAfterSync: Boolean = false,
)

@Entity(
    tableName = "abs_download_parts",
    primaryKeys = ["profileId", "itemId", "partType", "partKey"],
    indices = [Index("workId"), Index(value = ["profileId", "itemId"])],
)
data class AbsDownloadPartEntity(
    val profileId: String,
    val itemId: String,
    val partType: String,
    val partKey: String,
    val ino: String? = null,
    val expectedSize: Long? = null,
    val downloadedBytes: Long = 0L,
    val partDocumentUri: String? = null,
    val completedDocumentUri: String? = null,
    val state: String = "QUEUED",
    val workId: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)
