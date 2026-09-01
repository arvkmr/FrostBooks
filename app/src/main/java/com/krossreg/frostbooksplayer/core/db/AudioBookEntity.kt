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

/**
 * Audiobook metadata used by library-sized queries. The legacy [AudioBookEntity.image] BLOB is
 * intentionally absent: covers are path-backed and loading every compressed image on each Room
 * invalidation can consume hundreds of megabytes across simultaneous observers.
 */
data class AudioBookLibraryEntity(
    val id: Int,
    val name: String,
    val author: String,
    val narrator: String,
    val year: String,
    val source: String,
    val genre: String,
    val currentIndex: Int,
    val imageURL: String,
    val audioBookId: Long,
    val collectionId: Long?,
    val isLiked: Boolean,
    val addedOn: Long,
    val isFinished: Boolean,
    val isExcluded: Boolean,
    val lastActivity: Long,
    val origin: String,
    val remoteProfileId: String?,
    val remoteItemId: String?,
    val remoteLibraryId: String?,
    val availability: String,
    val downloadState: String,
)

data class AudioBookLibraryAndFiles(
    @Embedded val book: AudioBookLibraryEntity,
    @Relation(
        parentColumn = "audioBookId",
        entityColumn = "audioBookId",
    )
    val bookFiles: List<AudioBookFileEntity>,
)

fun AudioBookLibraryAndFiles.toAudioBookAndFiles(): AudioBookAndFiles = AudioBookAndFiles(
    book = AudioBookEntity(
        id = book.id,
        name = book.name,
        author = book.author,
        narrator = book.narrator,
        year = book.year,
        source = book.source,
        genre = book.genre,
        currentIndex = book.currentIndex,
        image = ByteArray(0),
        imageURL = book.imageURL,
        audioBookId = book.audioBookId,
        collectionId = book.collectionId,
        isLiked = book.isLiked,
        addedOn = book.addedOn,
        isFinished = book.isFinished,
        isExcluded = book.isExcluded,
        lastActivity = book.lastActivity,
        origin = book.origin,
        remoteProfileId = book.remoteProfileId,
        remoteItemId = book.remoteItemId,
        remoteLibraryId = book.remoteLibraryId,
        availability = book.availability,
        downloadState = book.downloadState,
    ),
    bookFiles = bookFiles,
)

fun AudioBookAndFiles.toLibraryBook(): AudioBookLibraryAndFiles = AudioBookLibraryAndFiles(
    book = AudioBookLibraryEntity(
        id = book.id,
        name = book.name,
        author = book.author,
        narrator = book.narrator,
        year = book.year,
        source = book.source,
        genre = book.genre,
        currentIndex = book.currentIndex,
        imageURL = book.imageURL,
        audioBookId = book.audioBookId,
        collectionId = book.collectionId,
        isLiked = book.isLiked,
        addedOn = book.addedOn,
        isFinished = book.isFinished,
        isExcluded = book.isExcluded,
        lastActivity = book.lastActivity,
        origin = book.origin,
        remoteProfileId = book.remoteProfileId,
        remoteItemId = book.remoteItemId,
        remoteLibraryId = book.remoteLibraryId,
        availability = book.availability,
        downloadState = book.downloadState,
    ),
    bookFiles = bookFiles,
)

/** Explicit projection kept next to the model so new library queries cannot regress to SELECT *. */
internal const val AUDIOBOOK_LIBRARY_COLUMNS = """
    id, name, author, narrator, year, source, genre, currentIndex, imageURL, audioBookId,
    collectionId, isLiked, addedOn, isFinished, isExcluded, lastActivity, origin,
    remoteProfileId, remoteItemId, remoteLibraryId, availability, downloadState
"""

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
