package com.krossreg.krossbooksmanagerplayer.core

import androidx.room.ColumnInfo
import androidx.room.Entity

@Entity(tableName = "audiofiles")

class AudioFileEntity(
    val id:String,
    @ColumnInfo(defaultValue ="0")var index:Int,
    @ColumnInfo(defaultValue ="")var path:String,
    @ColumnInfo(defaultValue ="")var String:String,
    @ColumnInfo(defaultValue ="")var durationInSecs:Int,
    @ColumnInfo(defaultValue ="")var elapsedSeconds:Float,


    ) {
}