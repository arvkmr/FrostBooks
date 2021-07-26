package com.krossreg.krossbooksmanagerplayer.core

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName="audiobooks")
class AudiobookEntity(
    var author:String,
    var narrator:String,
    var year:String,
    var source:String,
    var genre:String,
    var currentaudibleid:String,
    var currentIndex:Int,
    //all the audibles of a audiobook can have a single same id which we can store in this
    var audibleid:String,
    // have to add the enum part as well

    ){
    //auto generating the id
    @PrimaryKey(autoGenerate = true) var id=0
}