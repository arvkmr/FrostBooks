package com.krossreg.krossbooksmanagerplayer.core

import java.net.URI

class AudioBookFile(id:Long,index:Int,path:String,name:String,durationinSecs:Int,elapsedSeconds:Float,audioBookId:Long) {


    var id:Long = id

    /**
     * Index in the audiobook
     */
    var index:Int = index

    /**
     * Path of file
     */
    var path:String? = path

    /**
     * Name of the file
     */
    var name:String? = name

    /**
     * Total duration
     */
    var durationInSecs:Int? = durationinSecs

    /**
    Seconds played
     */
    var elapsedSeconds: Float = elapsedSeconds

    /**
     * All the files should have the same audio book id
     */
    var audioBookId:Long = audioBookId

}