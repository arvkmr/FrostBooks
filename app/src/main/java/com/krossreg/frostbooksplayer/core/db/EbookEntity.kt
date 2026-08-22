package com.krossreg.frostbooksplayer.core.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "ebooks",
    indices = [
        Index("collectionId"),
        Index(value = ["remoteProfileId", "remoteItemId"]),
        Index("remoteLibraryId"),
        Index("origin"),
    ],
)
data class EbookEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val name: String,
    val author: String,
    val path: String,
    val coverPath: String,
    val collectionId: Long? = null,
    val addedOn: Long = System.currentTimeMillis(),
    val progressPercent: Float = 0f,
    val lastReadPosition: Int = 0, // Character offset or paragraph index within chapter
    val lastReadChapter: Int = 0,
    val isFinished: Boolean = false,
    val isLiked: Boolean = false,
    val isExcluded: Boolean = false,
    val ebookId: Long = (Math.random() * 9000000000L).toLong() + 1000000000L,
    val lastActivity: Long = addedOn,
    @androidx.room.ColumnInfo(defaultValue = "'LOCAL'") val origin: String = MediaOrigin.LOCAL,
    val remoteProfileId: String? = null,
    val remoteItemId: String? = null,
    val remoteLibraryId: String? = null,
    @androidx.room.ColumnInfo(defaultValue = "'ON_DEVICE'") val availability: String = MediaAvailability.ON_DEVICE,
    @androidx.room.ColumnInfo(defaultValue = "'NONE'") val downloadState: String = RemoteDownloadState.NONE,
)
