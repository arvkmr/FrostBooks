package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.room.*

@Entity(tableName="audiobooks")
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
    //all the audibles of a audiobook can have a single same id which we can store in this
    var audioBookId:Long,

    var isLiked:Boolean,
    var addedOn:Long,
    var isFinished:Boolean

    )

@Entity(tableName = "audiofiles")

data class AudioBookFileEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    @ColumnInfo(defaultValue ="") var audioBookId:Long,
    @ColumnInfo(defaultValue ="0")var index:Int?,
    @ColumnInfo(defaultValue ="")var path:String,
    @ColumnInfo(defaultValue ="")var name:String,
    @ColumnInfo(defaultValue ="")var durationInSecs:Float,
    @ColumnInfo(defaultValue ="")var elapsedSeconds:Float,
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

