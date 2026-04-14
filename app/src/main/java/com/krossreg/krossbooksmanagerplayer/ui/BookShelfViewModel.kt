package com.krossreg.krossbooksmanagerplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookAndFiles
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import kotlinx.coroutines.launch

class BookShelfViewModel(private val repository: AudioRepository) : ViewModel() {

    val books: LiveData<List<AudioBookAndFiles>> = repository.books

    fun getAudioBooksAsDomainModels(audioBookAndFiles: List<AudioBookAndFiles>): List<AudioBook> {
        return audioBookAndFiles.map { it.toAudioBook() }
    }
}

// Extension function to convert entity to domain model
fun AudioBookAndFiles.toAudioBook(): AudioBook {
    val audioBook = AudioBook()
    audioBook.audioBookId = book.audioBookId
    audioBook.name = book.name
    audioBook.author = book.author
    audioBook.narrator = book.narrator
    audioBook.year = book.year
    audioBook.source = book.source
    audioBook.genre = book.genre
    audioBook.currentIndex = book.currentIndex
    audioBook.isLiked = book.isLiked
    audioBook.addedOn = book.addedOn
    audioBook.isFinished = book.isFinished
    audioBook.albumArt = book.image
    audioBook.albumArtURL = book.imageURL
    
    // Convert audio files
    book.bookFiles.forEach { fileEntity ->
        val audioFile = com.krossreg.krossbooksmanagerplayer.core.AudioFile(
            id = fileEntity.id.toLong(),
            index = fileEntity.index ?: 0,
            path = fileEntity.path,
            name = fileEntity.name,
            durationinSecs = fileEntity.durationInSecs,
            elapsedSeconds = fileEntity.elapsedSeconds,
            audioBookId = fileEntity.audioBookId,
            size = fileEntity.size
        )
        audioBook.audioFileList.add(audioFile)
    }
    
    return audioBook
}