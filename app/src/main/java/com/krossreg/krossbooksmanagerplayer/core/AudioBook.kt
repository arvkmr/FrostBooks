package com.krossreg.krossbooksmanagerplayer.core

import android.graphics.Bitmap
import android.media.Image
import java.util.*

class AudioBook {

    var audioBookId:Long = 0

    var author:String = ""

    var narrator:String = ""
    var year:String = ""
    var source:String = ""
    var genre:String = ""

    var albumArt: ByteArray? = null
     var albumArtURL :String =""
    enum class FavState {
        /** the Book is neither liked nor disliked  */
        NONE,
        /** the Book is liked  */
        LIKED,
        /** the Book is disliked  */
        DISLIKED
    }

    var currentIndex:Int = 0
    var audioBookFileList:LinkedList<AudioBookFile> = LinkedList<AudioBookFile>()

    var favState: FavState = FavState.NONE;

}