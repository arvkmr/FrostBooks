package com.krossreg.frostbooksplayer.core.db

import androidx.room.*

@Entity(tableName="audiobooks", indices = [Index("audioBookId"), Index("collectionId")])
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
    var lastActivity: Long = 0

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

