package com.krossreg.krossbooksmanagerplayer.core

import java.util.*

class AudioBook {

    var audioBookId:String? = null

    var author:String? = null

    var narrator:String? = null
    var year:String? = null
    var source:String? = null
    var genre:String? = null


    enum class FavState {
        /** the Book is neither liked nor disliked  */
        NONE,
        /** the Book is liked  */
        LIKED,
        /** the Book is disliked  */
        DISLIKED
    }
    var currentAudioFile: AudioFile? = null
    var currentIndex:Int = 0
    var audioFileList:LinkedList<AudioFile> = LinkedList<AudioFile>()

    var favState: FavState = FavState.NONE;
}