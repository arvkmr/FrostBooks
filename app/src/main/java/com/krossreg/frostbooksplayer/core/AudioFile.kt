package com.krossreg.frostbooksplayer.core

import java.net.URI

data class AudioFile(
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
    var size: Long) {

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioFile) return false
        return audioBookId == other.audioBookId &&
            path == other.path &&
            startTimeMs == other.startTimeMs
    }

    override fun hashCode(): Int {
        var result = audioBookId.hashCode()
        result = 31 * result + path.hashCode()
        result = 31 * result + startTimeMs.hashCode()
        return result
    }
}
