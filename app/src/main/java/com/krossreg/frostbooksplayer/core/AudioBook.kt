package com.krossreg.frostbooksplayer.core

import java.util.*

class AudioBook {

    var audioBookId:Long = 0

    var name:String = ""
    var author:String = ""
    var narrator:String = ""
    var year:String = ""
    var source:String = ""
    var genre:String = ""

    var albumArt: ByteArray? = null
    var albumArtURL :String =""

    /**
     * Index of the file that was last played
     */
    var currentIndex:Int = 0

    /**
     * All files of this audiobook
     */
    var audioFileList:LinkedList<AudioFile> = LinkedList<AudioFile>()

    /**
     * If its a favorite
     */
    var isLiked = false

    /**
     * Date in linux timestamp
     */
    var addedOn:Long = 0

    var size:Long = 0
    /**
     * true if the book was finished, will be reset if the book is restarted again.
     */
    var isFinished = false
    var collectionId: Long? = null
    var lastActivity: Long = 0


}
