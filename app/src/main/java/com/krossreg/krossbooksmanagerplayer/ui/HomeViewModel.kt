package com.krossreg.krossbooksmanagerplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.map
import androidx.lifecycle.switchMap
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioFile
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookAndFiles
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.db.CollectionEntity

class HomeViewModel(private val repository: AudioRepository) : ViewModel() {

    private val refreshTrigger = MutableLiveData(Unit)

    val allBooks: LiveData<List<AudioBook>> = refreshTrigger.switchMap {
        repository.books.map { list ->
            list.map { transform(it) }
        }
    }

    fun refresh() {
        refreshTrigger.value = Unit
    }

    val started: LiveData<List<AudioBook>> = allBooks.map { list ->
        list.filter { book ->
            val hasProgress = book.audioFileList.any { it.elapsedSeconds > 0 }
            hasProgress && !book.isFinished
        }
    }

    val finished: LiveData<List<AudioBook>> = allBooks.map { list ->
        list.filter { it.isFinished }
    }

    val recentlyAdded: LiveData<List<AudioBook>> = allBooks.map { list ->
        // Last 30 days
        val oneMonthAgo = System.currentTimeMillis() - 2592000000L
        list.filter { it.addedOn > oneMonthAgo }.sortedByDescending { it.addedOn }
    }

    val collections: LiveData<List<CollectionEntity>> = refreshTrigger.switchMap {
        repository.allCollections
    }

    val authors: LiveData<List<CollectionEntity>> = allBooks.map { books ->
        books.filter { it.author.isNotBlank() }
            .groupBy { it.author.trim().lowercase() }
            .map { (_, authorBooks) ->
                val authorName = authorBooks.first().author.trim()
                CollectionEntity(
                    name = authorName,
                    path = "author://$authorName",
                    bookCount = authorBooks.size,
                    coverArt = authorBooks.firstOrNull { it.albumArt?.isNotEmpty() == true }?.albumArt
                )
            }.sortedBy { it.name }
    }

    val lastPlayed: LiveData<AudioBook?> = allBooks.map { list ->
        list.filter { !it.isFinished }
            .flatMap { it.audioFileList }
            .filter { it.elapsedSeconds > 0 }
            .maxByOrNull { it.id } // This is a rough proxy, ideally we'd have a 'lastPlayed' timestamp
            ?.let { file -> list.find { it.audioBookId == file.audioBookId } }
    }

    private fun transform(entity: AudioBookAndFiles): AudioBook {
        val book = AudioBook()
        book.audioBookId = entity.book.audioBookId
        book.name = entity.book.name
        book.author = entity.book.author
        book.genre = entity.book.genre
        book.albumArt = entity.book.image
        book.albumArtURL = entity.book.imageURL
        book.narrator = entity.book.narrator
        book.year = entity.book.year
        book.source = entity.book.source
        book.isLiked = entity.book.isLiked
        book.addedOn = entity.book.addedOn
        book.isFinished = entity.book.isFinished
        
        var totalSize = 0L
        for (fileEntity in entity.bookFiles) {
            val audioFile = AudioFile(
                id = fileEntity.id.toLong(),
                index = fileEntity.index ?: 0,
                path = fileEntity.path,
                name = fileEntity.name,
                durationinSecs = fileEntity.durationInSecs,
                elapsedSeconds = fileEntity.elapsedSeconds,
                audioBookId = fileEntity.audioBookId,
                startTimeMs = fileEntity.startTimeMs,
                size = fileEntity.size,
                artist = book.author,
                album = book.name,
                cover = book.albumArt
            )
            book.audioFileList.add(audioFile)
            totalSize += fileEntity.size
        }
        book.size = totalSize
        return book
    }
}
