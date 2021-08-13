package com.krossreg.krossbooksmanagerplayer.core

import java.util.*

class AudioBook {

    var audioBookId:Long = 0

    var author:String? = null

    var narrator:String? = null
    var year:String? = null
    var source:String? = null
    var genre:String? = null

    var albumAlbumArt:String? = null

    enum class FavState {
        /** the Book is neither liked nor disliked  */
        NONE,
        /** the Book is liked  */
        LIKED,
        /** the Book is disliked  */
        DISLIKED
    }
    var currentAudioBookFile: AudioBookFile? = null
    var currentIndex:Int = 0
    var audioBookFileList:LinkedList<AudioBookFile> = LinkedList<AudioBookFile>()

    var favState: FavState = FavState.NONE;
}