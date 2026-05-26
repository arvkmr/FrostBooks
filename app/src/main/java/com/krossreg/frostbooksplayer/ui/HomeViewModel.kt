package com.krossreg.frostbooksplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asLiveData
import androidx.lifecycle.map
import androidx.lifecycle.switchMap
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import androidx.lifecycle.MediatorLiveData

class HomeViewModel(private val repository: AudioRepository) : ViewModel() {

    private val refreshTrigger = MutableLiveData(Unit)

    val allAudioBooks: LiveData<List<AudioBook>> = refreshTrigger.switchMap {
        repository.books.map { list ->
            list.map { transform(it) }
        }
    }

    val allEbooks: LiveData<List<EbookEntity>> = refreshTrigger.switchMap {
        repository.getAllEbooks().asLiveData()
    }

    val allItems: LiveData<List<HomeItem>> = MediatorLiveData<List<HomeItem>>().apply {
        addSource(allAudioBooks) { audioBooks ->
            val ebooks = allEbooks.value ?: emptyList()
            value = combine(audioBooks, ebooks).sortedByDescending { it.addedOn }
        }
        addSource(allEbooks) { ebooks ->
            val audioBooks = allAudioBooks.value ?: emptyList()
            value = combine(audioBooks, ebooks).sortedByDescending { it.addedOn }
        }
    }

    private fun combine(audioBooks: List<AudioBook>, ebooks: List<EbookEntity>): List<HomeItem> {
        val items = mutableListOf<HomeItem>()
        items.addAll(audioBooks.map { HomeItem.AudioBookItem(it) })
        items.addAll(ebooks.map { HomeItem.EbookItem(it) })
        return items
    }

    fun refresh() {
        refreshTrigger.value = Unit
    }

    val started: LiveData<List<HomeItem>> = allItems.map { list ->
        list.filter { item ->
            when (item) {
                is HomeItem.AudioBookItem -> {
                    val hasProgress = item.book.audioFileList.any { it.elapsedSeconds > 0 }
                    hasProgress && !item.book.isFinished
                }
                is HomeItem.EbookItem -> {
                    item.ebook.progressPercent > 0 && !item.ebook.isFinished
                }
            }
        }.sortedByDescending { it.lastActivity }
    }

    val finished: LiveData<List<HomeItem>> = allItems.map { list ->
        list.filter { it.isFinished }
    }

    val recentlyAdded: LiveData<List<HomeItem>> = allItems.map { list ->
        // Last 30 days
        val oneMonthAgo = System.currentTimeMillis() - 2592000000L
        list.filter { it.addedOn > oneMonthAgo }.sortedByDescending { it.addedOn }
    }

    val collections: LiveData<List<CollectionEntity>> = refreshTrigger.switchMap {
        repository.allCollections
    }

    val authors: LiveData<List<CollectionEntity>> = allItems.map { items ->
        items.filter { it.author.isNotBlank() }
            .groupBy { it.author.trim().lowercase() }
            .map { (_, authorItems) ->
                val authorName = authorItems.first().author.trim()
                CollectionEntity(
                    name = authorName,
                    path = "author://$authorName",
                    bookCount = authorItems.size,
                    coverArt = authorItems.firstNotNullOfOrNull { item ->
                        when (item) {
                            is HomeItem.AudioBookItem -> item.book.albumArt.takeIf { it?.isNotEmpty() == true }
                            else -> null
                        }
                    }
                )
            }.sortedBy { it.name }
    }

    val lastPlayed: LiveData<HomeItem?> = allItems.map { list ->
        list.filter { !it.isFinished && it.lastActivity > 0 }
            .maxByOrNull { it.lastActivity }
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
        book.lastActivity = entity.book.lastActivity
        
        var totalSize = 0L
        val sortedFiles = entity.bookFiles.sortedBy { it.index ?: 0 }
        for (fileEntity in sortedFiles) {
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
