package com.krossreg.krossbooksmanagerplayer.core

import java.net.URI

class AudioFile(
    var id: Long,
    /**
     * Index in the audiobook
     */
     var index: Int,

    /**
     * Path of file
     */
    var path:String,

    /**
     * Name of the file
     */
    var name:String,
    /**
     * Total duration
     */

    var durationinSecs:Float,

    /**
    Seconds played
     */
    var elapsedSeconds:Float,

    /**
     * All the files should have the same audio book id
     */

    var audioBookId:Long,

    /**
     * Metadata for Media3 notification
     */
    var artist: String? = null,
    var album: String? = null,
    var cover: ByteArray? = null,

    /**
     * Start time in milliseconds (for chapters within a single file)
     */
    var startTimeMs: Long = 0,

    /**
     *
    size of the file
     */
    var size: Long)
