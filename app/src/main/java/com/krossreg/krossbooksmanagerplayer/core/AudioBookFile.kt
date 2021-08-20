package com.krossreg.krossbooksmanagerplayer.core

import java.net.URI

class AudioBookFile(id:Long,index:Int,path:String,name:String,durationinSecs:Int,elapsedSeconds:Float,audioBookId:Long) {


    var id:Long = id

    var index:Int = index

    var path:String? = path

    var name:String? = name

    var durationInSecs:Int? = durationinSecs

    var elapsedSeconds: Float = elapsedSeconds

    var audioBookId:Long = audioBookId

}