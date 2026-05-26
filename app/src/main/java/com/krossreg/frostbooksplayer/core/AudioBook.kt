package com.krossreg.frostbooksplayer.core

import java.util.*

data class AudioBook(
    var audioBookId: Long = 0,
    var name: String = "",
    var author: String = "",
    var narrator: String = "",
    var year: String = "",
    var source: String = "",
    var genre: String = "",
    var albumArt: ByteArray? = null,
    var albumArtURL: String = "",
    var currentIndex: Int = 0,
    var audioFileList: LinkedList<AudioFile> = LinkedList<AudioFile>(),
    var isLiked: Boolean = false,
    var addedOn: Long = 0,
    var size: Long = 0,
    var isFinished: Boolean = false,
    var collectionId: Long? = null,
    var lastActivity: Long = 0
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioBook) return false

        if (audioBookId != other.audioBookId) return false
        if (name != other.name) return false
        if (author != other.author) return false
        if (narrator != other.narrator) return false
        if (year != other.year) return false
        if (source != other.source) return false
        if (genre != other.genre) return false
        if (albumArtURL != other.albumArtURL) return false
        if (currentIndex != other.currentIndex) return false
        if (isLiked != other.isLiked) return false
        if (addedOn != other.addedOn) return false
        if (size != other.size) return false
        if (isFinished != other.isFinished) return false
        if (collectionId != other.collectionId) return false
        if (lastActivity != other.lastActivity) return false
        
        // Check if audioFileList is equal (LinkedList.equals checks elements)
        if (audioFileList != other.audioFileList) return false
        
        // Skip albumArt content check for performance
        return true
    }

    override fun hashCode(): Int {
        var result = audioBookId.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + author.hashCode()
        result = 31 * result + narrator.hashCode()
        result = 31 * result + year.hashCode()
        result = 31 * result + source.hashCode()
        result = 31 * result + genre.hashCode()
        result = 31 * result + albumArtURL.hashCode()
        result = 31 * result + currentIndex
        result = 31 * result + audioFileList.hashCode()
        result = 31 * result + isLiked.hashCode()
        result = 31 * result + addedOn.hashCode()
        result = 31 * result + size.hashCode()
        result = 31 * result + isFinished.hashCode()
        result = 31 * result + (collectionId?.hashCode() ?: 0)
        result = 31 * result + lastActivity.hashCode()
        return result
    }
}
