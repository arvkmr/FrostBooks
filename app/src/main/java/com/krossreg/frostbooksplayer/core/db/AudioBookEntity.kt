package com.krossreg.frostbooksplayer.core.db

import androidx.room.*

@Entity(
    tableName="audiobooks",
    indices = [
        Index("audioBookId"),
        Index("collectionId"),
        Index(value = ["remoteProfileId", "remoteItemId"]),
        Index("remoteLibraryId"),
        Index("origin"),
    ],
)
class AudioBookEntity(

    @PrimaryKey(autoGenerate = true) var id: Int =0,

    var name:String,
    var author:String,
    var narrator:String,
    var year:String,
    var source:String,
    var genre:String,
    var currentIndex:Int,
    var image : ByteArray,
    var imageURL : String,
    var audioBookId:Long,
    var collectionId: Long? = null,
    var isLiked:Boolean,
    var addedOn:Long,
    var isFinished:Boolean,
    var isExcluded: Boolean = false,
    var lastActivity: Long = 0,
    @ColumnInfo(defaultValue = "'LOCAL'") var origin: String = MediaOrigin.LOCAL,
    var remoteProfileId: String? = null,
    var remoteItemId: String? = null,
    var remoteLibraryId: String? = null,
    @ColumnInfo(defaultValue = "'ON_DEVICE'") var availability: String = MediaAvailability.ON_DEVICE,
    @ColumnInfo(defaultValue = "'NONE'") var downloadState: String = RemoteDownloadState.NONE,

    )

@Entity(tableName = "audiofiles", indices = [Index("audioBookId")])

data class AudioBookFileEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    @ColumnInfo(defaultValue ="") var audioBookId:Long,
    @ColumnInfo(defaultValue ="0")var index:Int?,
    @ColumnInfo(defaultValue ="")var path:String,
    @ColumnInfo(defaultValue ="")var name:String,
    @ColumnInfo(defaultValue ="")var durationInSecs:Float,
    @ColumnInfo(defaultValue ="")var elapsedSeconds:Float,
    @ColumnInfo(defaultValue ="0")var startTimeMs:Long = 0,
    @ColumnInfo(defaultValue ="")var size:Long,

    ) {
}


data class AudioBookAndFiles(
    @Embedded val book: AudioBookEntity,
    @Relation(
        parentColumn = "audioBookId",
        entityColumn = "audioBookId"
    )
    val bookFiles: List<AudioBookFileEntity>
)

data class CollectionAddedOn(
    val collectionId: Long,
    val maxAddedOn: Long
)

object MediaOrigin {
    const val LOCAL = "LOCAL"
    const val AUDIOBOOKSHELF = "AUDIOBOOKSHELF"
}

object MediaAvailability {
    const val ON_DEVICE = "ON_DEVICE"
    const val REMOTE_ONLY = "REMOTE_ONLY"
    const val UNAVAILABLE = "UNAVAILABLE"
}

object RemoteDownloadState {
    const val NONE = "NONE"
    const val QUEUED = "QUEUED"
    const val DOWNLOADING = "DOWNLOADING"
    const val DOWNLOADED = "DOWNLOADED"
    const val FAILED = "FAILED"
}
