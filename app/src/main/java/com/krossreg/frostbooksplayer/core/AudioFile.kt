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

        if (id != other.id) return false
        if (index != other.index) return false
        if (path != other.path) return false
        if (name != other.name) return false
        if (durationinSecs != other.durationinSecs) return false
        if (elapsedSeconds != other.elapsedSeconds) return false
        if (audioBookId != other.audioBookId) return false
        if (artist != other.artist) return false
        if (album != other.album) return false
        if (startTimeMs != other.startTimeMs) return false
        if (size != other.size) return false
        // Skip cover for performance and because it rarely changes with other metadata
        return true
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + index
        result = 31 * result + path.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + durationinSecs.hashCode()
        result = 31 * result + elapsedSeconds.hashCode()
        result = 31 * result + audioBookId.hashCode()
        result = 31 * result + (artist?.hashCode() ?: 0)
        result = 31 * result + (album?.hashCode() ?: 0)
        result = 31 * result + startTimeMs.hashCode()
        result = 31 * result + size.hashCode()
        return result
    }
}
