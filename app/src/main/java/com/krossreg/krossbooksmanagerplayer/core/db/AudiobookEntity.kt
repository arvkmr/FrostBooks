package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.room.*
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioBookFile

@Entity(tableName="audiobooks")
class AudiobookEntity(

    @PrimaryKey(autoGenerate = true) var id: Int =0,

    var author:String,
    var narrator:String,
    var year:String,
    var source:String,
    var genre:String,
    var currentIndex:Int,
    //all the audibles of a audiobook can have a single same id which we can store in this
    var audioBookId:String,

    )



@Entity(tableName = "audiofiles")

data class AudioFileEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    @ColumnInfo(defaultValue ="") var audioBookId:String,
    @ColumnInfo(defaultValue ="0")var index:Int,
    @ColumnInfo(defaultValue ="")var path:String,
    @ColumnInfo(defaultValue ="")var String:String,
    @ColumnInfo(defaultValue ="")var durationInSecs:Int,
    @ColumnInfo(defaultValue ="")var elapsedSeconds:Float,


    ) {
}


data class AudioBookAndFiles(
    @Embedded val book: AudioBook,
    @Relation(
        parentColumn = "audioBookId",
        entityColumn = "audioBookId"
    )
    val files: List<AudioBookFile>
)

